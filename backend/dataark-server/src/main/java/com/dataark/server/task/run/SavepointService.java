package com.dataark.server.task.run;

import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.engine.SavepointPaths;
import com.dataark.server.task.run.SavepointRepository.SavepointRecord;
import com.dataark.server.task.run.SavepointRepository.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 保存点管理（B03，见 ADR-0028）。
 *
 * <p>解决的现实问题：保存点过去只作为「run 的一个字段」存在。任务跑第 3 次生成一个保存点，
 * 第 5 次又覆盖了字段，前一个就从平台视野里消失了——文件还在磁盘/HDFS 上，
 * 没人知道它存在、也没人清理。`/tmp` 被撑满、恢复时不知道能用哪个，都是这么来的。
 *
 * <p>两条刻意的边界：
 * <ol>
 *   <li><b>删除必须真的由 Flink 执行</b>（`POST /savepoint-disposal`）：文件可能在
 *       HDFS/S3 上，平台没有对应客户端。删除是破坏性操作，引擎不可用时明确失败，
 *       **绝不"记一笔已删除"骗人**；</li>
 *   <li><b>不做自动清理</b>：保存点就是恢复点，自动删可能删掉唯一的救命稻草。
 *       平台只提供"哪些可以清"的清单，由人决定（保留期只用于标记，不自动执行）。</li>
 * </ol>
 */
@Service
public class SavepointService {

    private static final Logger log = LoggerFactory.getLogger(SavepointService.class);

    private final SavepointRepository repository;
    private final CdcEngineClient engineClient;
    private final AuditLogRepository auditLogRepository;

    public SavepointService(SavepointRepository repository, CdcEngineClient engineClient,
                            AuditLogRepository auditLogRepository) {
        this.repository = repository;
        this.engineClient = engineClient;
        this.auditLogRepository = auditLogRepository;
    }

    /** 登记一个保存点（停止成功、巡检补回路径时调用）。 */
    public void register(String taskId, String runId, String path, String triggerId) {
        try {
            repository.register(taskId, runId, path, triggerId);
        } catch (RuntimeException e) {
            // 登记失败不该让停止/巡检失败：保存点文件已经写出来了，登记只是"记个账"
            log.warn("保存点登记失败 task={} path={}: {}", taskId, path, e.getMessage());
        }
    }

    /** 某任务的保存点列表。 */
    public List<SavepointView> listByTask(String taskId) {
        return repository.findByTask(taskId).stream()
                .map(record -> new SavepointView(
                        record.id(), record.taskId(), record.runId(), record.path(), record.status(),
                        record.message(), record.createdAt(), record.deletedAt(),
                        repository.usedByActiveRun(record.path())))
                .toList();
    }

    /** 所有可用保存点（供清理评估）。 */
    public List<SavepointView> listActive() {
        return repository.findActive().stream()
                .map(record -> new SavepointView(
                        record.id(), record.taskId(), record.runId(), record.path(), record.status(),
                        record.message(), record.createdAt(), record.deletedAt(),
                        repository.usedByActiveRun(record.path())))
                .toList();
    }

    /**
     * 删除一个保存点。
     *
     * <p>顺序很重要：**先同步调用 Flink 触发删除，再轮询结果，最后才更新状态**。
     * 反过来（先标 DELETED 再调接口）会出现"平台说删了、文件还在"的假象。
     */
    public SavepointView delete(long id) {
        SavepointRecord record = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("保存点不存在: " + id));
        if (record.status() == Status.DELETED) {
            throw ApiException.conflict("该保存点已删除: " + record.path());
        }
        if (record.status() == Status.DELETING) {
            throw ApiException.conflict("该保存点正在删除中，请稍后刷新");
        }
        if (repository.usedByActiveRun(record.path())) {
            // 删掉正在被使用的恢复点，可能让下一次升级无法回滚
            throw ApiException.conflict(
                    "该保存点正被活跃运行使用，不能删除：" + record.path());
        }

        repository.markStatus(id, Status.DELETING, null);
        String triggerId = newTriggerId();
        try {
            triggerId = engineClient.disposeSavepoint(record.path(), triggerId);
        } catch (RuntimeException e) {
            String reason = "删除请求失败：" + e.getMessage();
            repository.markStatus(id, Status.FAILED, reason);
            auditLogRepository.recordFailure("SAVEPOINT_DELETE", "task_savepoint", String.valueOf(id),
                    "path=" + record.path() + ",reason=" + reason);
            throw ApiException.conflict(reason + "；保存点未被删除");
        }

        // 轮询删除结果：COMPLETED 才算删掉；失败要如实记录原因
        FlinkRestClient.SavepointOperation operation = pollDisposal(triggerId);
        if (operation == null) {
            repository.markStatus(id, Status.DELETING,
                    "删除操作仍在进行（triggerId=" + triggerId + "），稍后刷新");
            return view(id);
        }
        if (operation.failed()) {
            String reason = "Flink 删除失败：" + operation.failureCause();
            repository.markStatus(id, Status.FAILED, reason);
            auditLogRepository.recordFailure("SAVEPOINT_DELETE", "task_savepoint", String.valueOf(id),
                    "path=" + record.path() + ",reason=" + reason);
            throw ApiException.conflict(reason);
        }

        // file:// 删除后平台能真的验证目录是否释放；分布式路径平台读不了，只能信 Flink
        String verify = verifyReleased(record.path());
        repository.markStatus(id, Status.DELETED,
                verify == null ? "已由 Flink 删除（分布式路径，平台无法复查）" : verify);
        auditLogRepository.record("SAVEPOINT_DELETE", "task_savepoint", String.valueOf(id),
                "path=" + record.path() + (verify == null ? "" : ",verify=" + verify));
        return view(id);
    }

    /** 有界轮询（最多约 15 秒），拿不到结果就返回 null 表示"还在进行"。 */
    private FlinkRestClient.SavepointOperation pollDisposal(String triggerId) {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            FlinkRestClient.SavepointOperation operation;
            try {
                operation = engineClient.disposalOperation(triggerId);
            } catch (RuntimeException e) {
                log.warn("查询保存点删除状态失败 triggerId={}: {}", triggerId, e.getMessage());
                return null;
            }
            if (operation == null) {
                return null;
            }
            if (operation.failed() || operation.completed()) {
                return operation;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * 本地路径删除后复查目录是否真的没了。
     *
     * @return 复查说明；分布式路径返回 null 表示无法复查
     */
    private String verifyReleased(String path) {
        String scheme = SavepointPaths.schemeOf(path);
        if (!"file".equals(scheme)) {
            return null;
        }
        Path local = SavepointPaths.toLocalPath(path);
        boolean exists = Files.exists(local);
        if (exists) {
            // Flink 报成功但目录还在：如实报告，别当成功
            throw ApiException.conflict(
                    "Flink 报告删除完成，但目录仍然存在：" + local + "；请人工确认");
        }
        return "已复查本地目录不存在：" + local;
    }

    private SavepointView view(long id) {
        SavepointRecord record = repository.findById(id)
                .orElseThrow(() -> ApiException.notFound("保存点不存在: " + id));
        return new SavepointView(record.id(), record.taskId(), record.runId(), record.path(),
                record.status(), record.message(), record.createdAt(), record.deletedAt(),
                repository.usedByActiveRun(record.path()));
    }

    /** Flink 要求 triggerId 为 32 位小写十六进制。 */
    private static String newTriggerId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 保存点视图。
     *
     * @param inUse 是否正被活跃运行使用（前端据此禁用删除按钮）
     */
    public record SavepointView(
            long id,
            String taskId,
            String runId,
            String path,
            Status status,
            String message,
            Instant createdAt,
            Instant deletedAt,
            boolean inUse) {
    }
}
