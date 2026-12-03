package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.task.dto.TaskView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * 任务列表 N+1 查询（B08）。
 *
 * <p>验收口径是「查询数不随任务数增长」。这里用**调用形状**来证明：
 * 列表只允许调用一次批量方法（{@code findByIds} / {@code findCurrentVersions}），
 * **绝不能**出现按单个任务查询的方法（{@code findById} / {@code findVersion}）。
 *
 * <p>为什么不用"数 JdbcTemplate 语句数"：那要替换容器里的 bean，容易因为
 * 注入优先级没生效而变成"永远 0 次"的假通过（第一版就踩了这个坑，自检抓到了）。
 * 断言调用形状更直接，也不依赖 Spring 容器装配细节。
 */
@ExtendWith(MockitoExtension.class)
class TaskListNPlusOneTest {

    @Mock
    private TaskRepository taskRepository;

    @Mock
    private DataSourceRepository datasourceRepository;

    @Mock
    private com.dataark.server.task.TaskSpecAssembler assembler;

    @Mock
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Mock
    private com.dataark.server.common.audit.AuditLogRepository auditLogRepository;

    @InjectMocks
    private TaskService taskService;

    @Test
    @DisplayName("B08：列表只做 3 次批量查询，与任务数无关（原实现是 1 + 3N）")
    void listUsesBatchQueriesOnly() {
        int taskCount = 50;
        List<TaskRecord> tasks = new ArrayList<>();
        for (int i = 0; i < taskCount; i++) {
            tasks.add(task("task_" + i, "ds_src", "ds_sink"));
        }
        when(taskRepository.findAll()).thenReturn(tasks);
        when(taskRepository.findCurrentVersions()).thenReturn(List.of());
        when(datasourceRepository.findByIds(anyCollection())).thenReturn(List.of());

        List<TaskView> views = taskService.list();

        assertThat(views).hasSize(taskCount);
        // 批量：各一次，与 50 个任务无关
        verify(taskRepository, times(1)).findAll();
        verify(taskRepository, times(1)).findCurrentVersions();
        verify(datasourceRepository, times(1)).findByIds(anyCollection());
        // N+1 的回归防线：任何按单个任务/单个数据源的查询都不允许出现在列表路径上
        verify(taskRepository, never()).findVersion(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt());
        verify(datasourceRepository, never()).findById(org.mockito.ArgumentMatchers.anyString());
    }

    @Test
    @DisplayName("B08：批量取回后仍能正确拼出源/目标数据源与当前版本")
    void listAssemblesFromBatchResults() {
        TaskRecord task = task("task_x", "ds_src", "ds_sink");
        when(taskRepository.findAll()).thenReturn(List.of(task));
        when(taskRepository.findCurrentVersions()).thenReturn(List.of(
                new TaskVersionRecord("task_x_v2", "task_x", 2, "{}", "sum", null,
                        Instant.now(), "test")));
        when(datasourceRepository.findByIds(anyCollection())).thenReturn(List.of(
                datasource("ds_src", "源库"), datasource("ds_sink", "目标库")));

        TaskView view = taskService.list().get(0);

        // 数据源名字来自批量结果；版本来自 join 结果（取不到就会是 null，测试会失败）
        assertThat(view.source().name()).isEqualTo("源库");
        assertThat(view.sink().name()).isEqualTo("目标库");
        assertThat(view.currentVersion()).isEqualTo(2);
        // 版本内容来自 join 结果：取不到就会是 null（说明 join 或内存拼装写错）
        assertThat(view.latestChecksum()).isEqualTo("sum");
    }

    private static TaskRecord task(String id, String sourceId, String sinkId) {
        return new TaskRecord(id, "任务 " + id, null, sourceId, sinkId, TaskStatus.ENABLED, 2, 1,
                "lenient", null, Instant.now(), Instant.now());
    }

    private static DataSourceRecord datasource(String id, String name) {
        return new DataSourceRecord(id, name, DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo",
                "reader", DataSourceStatus.UP, null, 1, null, Instant.now(), Instant.now(), null, null);
    }
}
