package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.dataark.engine.pipeline.FlinkCdcYamlGenerator;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecValidator;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 「快照不加锁」开关的**跨模块**边界：数据源存储值 → 组装 TaskSpec → 校验 → 生成 YAML。
 *
 * <p>为什么单列这个测试：平台的规范值是 {@code NONE}（{@code DataSourceService} 存这个、
 * 前端开关也按它比较），而 Debezium 的取值是小写 {@code none}。
 * 修复前 {@link com.dataark.engine.spec.MySqlSource} 原样透传，于是引擎校验白名单（小写）
 * 把数据源上的**合法**开关判成非法配置：
 * <pre>
 * 提交失败：配置校验未通过: source.snapshot.locking.mode 只允许 minimal_percona / none / minimal / extended
 * </pre>
 * 现场 2026-12-04 整条同步任务因此起不来，而且从"数据源页面看开关是好的"根本定位不到。
 *
 * <p>原来只有两端各自的用例（数据源 API 存 NONE / 引擎收小写），**没人测这两端接起来的样子**，
 * 所以这个缺陷能一路发布出去。这条用例就是那个缺口。
 */
class TaskSpecAssemblerSnapshotLockingTest {

    @Test
    @DisplayName("数据源开启「快照不加锁」（存 NONE）→ 组装后能通过校验，YAML 写小写 none")
    void storedNoneSurvivesAssemblyAndValidation() {
        TaskSpec spec = new TaskSpecAssembler().assemble(
                "snapshot-locking-cfg",
                "5400-5404",
                document(),
                mysqlSource("NONE"),
                dorisSink(),
                "source-password",
                "sink-password",
                "GMT+08:00");

        // 1) 校验必须通过——这一条就是现场失败的那一步（validate 失败即抛异常）
        assertThatCode(() -> TaskSpecValidator.validate(spec)).doesNotThrowAnyException();

        // 2) 送进 Flink 的取值必须是 Debezium 认识的规范小写（生成器会给标量加引号）
        assertThat(spec.source().snapshotLockingMode()).isEqualTo("none");
        assertThat(FlinkCdcYamlGenerator.generate(spec))
                .contains("debezium.snapshot.locking.mode: \"none\"")
                .doesNotContain("NONE");
    }

    @Test
    @DisplayName("未开启时不输出该选项（别把默认行为写死进 YAML）")
    void absentModeIsOmitted() {
        TaskSpec spec = new TaskSpecAssembler().assemble(
                "snapshot-locking-off",
                "5400-5404",
                document(),
                mysqlSource(null),
                dorisSink(),
                "source-password",
                "sink-password",
                "GMT+08:00");

        assertThatCode(() -> TaskSpecValidator.validate(spec)).doesNotThrowAnyException();
        assertThat(FlinkCdcYamlGenerator.generate(spec))
                .doesNotContain("debezium.snapshot.locking.mode");
    }

    private static TaskSpecDocument document() {
        return new TaskSpecDocument(
                "ds_mysql",
                "ds_doris",
                List.of("demo.orders"),
                List.of(new TableRouteSpec("demo.orders", "ods.orders", List.of())),
                1,
                "lenient",
                "5400-5404",
                null,
                false,
                false);
    }

    private static DataSourceRecord mysqlSource(String snapshotLockingMode) {
        Instant now = Instant.now();
        return new DataSourceRecord(
                "ds_mysql", "源库", DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo", "reader",
                DataSourceStatus.UP, now, 1, null, now, now, null, "GMT+08:00", snapshotLockingMode);
    }

    private static DataSourceRecord dorisSink() {
        Instant now = Instant.now();
        return new DataSourceRecord(
                "ds_doris", "目标库", DataSourceType.DORIS, "127.0.0.1", 9030, 8030, "ods", "writer",
                DataSourceStatus.UP, now, 1, null, now, now, null, null, null);
    }
}
