package com.dataark.server.task;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 历史任务的 server-id 回填（B06 迁移配套）。
 *
 * <p>V006 只加了列与唯一索引，历史行的 {@code server_id} 为空。这里在启动时：
 * <ol>
 *   <li>优先使用该任务**当前版本** spec_json 里的 serverId（历史真实值，最贴近原行为）；</li>
 *   <li>若该值已被别的任务占用（哈希派生时代很常见），改为重新分配一个空位；</li>
 *   <li>写入失败（并发或唯一约束）不启动失败，只记错误——遗留数据可以之后再修。</li>
 * </ol>
 *
 * <p>幂等：只处理 {@code server_id IS NULL} 的行，重复启动无副作用。
 */
@Component
public class ServerIdInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ServerIdInitializer.class);

    private final TaskRepository taskRepository;
    private final TaskService taskService;

    public ServerIdInitializer(TaskRepository taskRepository, TaskService taskService) {
        this.taskRepository = taskRepository;
        this.taskService = taskService;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<TaskRecord> pending = taskRepository.findWithoutServerId();
        if (pending.isEmpty()) {
            return;
        }
        int assigned = 0;
        for (TaskRecord task : pending) {
            try {
                String candidate = currentVersionServerId(task);
                String serverId = taskService.resolveServerId(task.id(), task.name(), candidate, new java.util.ArrayList<>());
                taskRepository.updateServerId(task.id(), serverId);
                assigned++;
            } catch (RuntimeException e) {
                log.warn("任务 {} 的 server-id 回填失败（可稍后手动处理）：{}", task.id(), e.getMessage());
            }
        }
        log.info("server-id 回填完成：本次处理 {} 个任务中的 {} 个", pending.size(), assigned);
    }

    /** 当前版本快照里的 serverId；读不到就返回 null（交给自动分配）。 */
    private String currentVersionServerId(TaskRecord task) {
        try {
            return taskService.documentOfVersion(task.id(), task.currentVersion()).serverId();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
