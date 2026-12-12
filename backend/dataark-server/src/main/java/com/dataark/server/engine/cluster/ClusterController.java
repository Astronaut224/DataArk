package com.dataark.server.engine.cluster;

import com.dataark.server.auth.SessionStore;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 专属集群的资源视图与安全回收接口（S1 方案 A 的"可见 + 可收拾"）。
 *
 * <p>为什么需要它：专属模式一旦开启，"现在有几套、各占多少内存、绑的哪个任务、还剩多少预算"
 * 必须一眼可见，否则运维只能靠 docker/ps 猜；而**销毁**是破坏性操作（会停掉作业），
 * 因此只有 ADMIN 能点，且必须先走正常停止（savepoint）——这里是最后手段。
 *
 * <p>权限：读所有登录用户可见（与「引擎设置」保持一致：透明利于排障）；销毁仅 ADMIN。
 */
@RestController
@RequestMapping("/api/v1/engine/clusters")
public class ClusterController {

    private final DedicatedClusterService clusters;

    public ClusterController(DedicatedClusterService clusters) {
        this.clusters = clusters;
    }

    /** 容量 + 实例清单（同一口径：准入与界面都读这里）。 */
    @GetMapping
    public ApiResponse<CapacityView> list() {
        return ApiResponse.ok(toView(clusters.capacity()), traceId());
    }

    /**
     * 强制作业所在集群销毁（异常退出/端口残留时的最后手段）。
     *
     * <p>不做 savepoint：这个接口的定位是"把资源收回来"，不是"优雅停机"。
     * 优雅停机必须走运行页的「停止」（会先生成保存点）。文案里把这点写清楚，
     * 避免有人用它当正常停止按钮。
     */
    @PostMapping("/{clusterId}/destroy")
    public ApiResponse<DestroyResult> destroy(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @PathVariable String clusterId) {
        if (!session.role().canManageEngine()) {
            throw ApiException.forbidden("只有 ADMIN 可以销毁专属集群（会停掉该集群上的作业）");
        }
        clusters.find(clusterId)
                .orElseThrow(() -> ApiException.notFound("专属集群不存在: " + clusterId));
        clusters.release(clusterId, "管理员手工销毁（user=" + session.username() + "）");
        return ApiResponse.ok(new DestroyResult(clusterId, "已销毁（进程已终止、日志已归档，"
                + "checkpoint 保留以便恢复；如需保留运行状态请下次用「停止」而不是强制销毁）"),
                traceId());
    }

    private CapacityView toView(DedicatedClusterService.Capacity capacity) {
        List<ClusterRow> rows = capacity.instances().stream()
                .map(instance -> new ClusterRow(instance.id(), instance.taskId(),
                        instance.taskVersion(), instance.runId(), instance.status().name(),
                        instance.endpoint().restUrl(), instance.jmPid(), instance.tmPid(),
                        instance.memoryMb(), instance.slots(), instance.lastError(),
                        instance.createdAt()))
                .toList();
        return new CapacityView(capacity.enabled(), capacity.clusters(), capacity.maxClusters(),
                capacity.usedMemoryMb(), capacity.budgetMemoryMb(), capacity.clusterMemoryMb(),
                capacity.jmMemoryMb(), capacity.tmMemoryMb(), capacity.jmMetaspaceMb(),
                capacity.tmMetaspaceMb(), rows);
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }

    /** 容量与实例清单。 */
    public record CapacityView(
            boolean enabled,
            int clusters,
            int maxClusters,
            int usedMemoryMb,
            int budgetMemoryMb,
            int clusterMemoryMb,
            int jmMemoryMb,
            int tmMemoryMb,
            int jmMetaspaceMb,
            int tmMetaspaceMb,
            List<ClusterRow> instances) {
    }

    /** 一行一个专属集群（不含口令等敏感信息）。 */
    public record ClusterRow(
            String id,
            String taskId,
            int taskVersion,
            String runId,
            String status,
            String restUrl,
            long jmPid,
            long tmPid,
            int memoryMb,
            int slots,
            String lastError,
            Instant createdAt) {
    }

    /** 销毁结果。 */
    public record DestroyResult(String clusterId, String message) {
    }
}
