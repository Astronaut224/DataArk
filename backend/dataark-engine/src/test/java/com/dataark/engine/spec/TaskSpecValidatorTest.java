package com.dataark.engine.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TaskSpecValidatorTest {

    private static TaskSpec valid() {
        return new TaskSpec(
                "demo-sync",
                1,
                "evolve",
                new MySqlSource("127.0.0.1", 3306, "demo", "reader", "pwd",
                        List.of("demo.orders"), "5400-5404", "Asia/Shanghai", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true),
                null);
    }

    private static List<String> problemsOf(TaskSpec spec) {
        try {
            TaskSpecValidator.validate(spec);
            throw new AssertionError("expected validation failure");
        } catch (TaskSpecException e) {
            return e.problems();
        }
    }

    @Test
    @DisplayName("合法配置通过校验")
    void acceptsValidSpec() {
        assertThatCode(() -> TaskSpecValidator.validate(valid())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("快照加锁模式为 none 时通过校验（现场 DBA 拒绝 RELOAD 的常见诉求）")
    void acceptsNoneSnapshotLockingMode() {
        assertThatCode(() -> TaskSpecValidator.validate(withLockingMode("none")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("大写 NONE 也必须通过校验（数据源开关存的就是这个规范值，现场 2026-12-04 被判非法）")
    void acceptsUppercaseNoneSnapshotLockingMode() {
        // 平台内部用 NONE 表示「快照不加锁」（DataSourceService#validatedSnapshotLockingMode 的返回值），
        // 而 Debezium 的取值是小写；这里钉住"大小写不同不算非法配置"。
        assertThatCode(() -> TaskSpecValidator.validate(withLockingMode("NONE")))
                .doesNotThrowAnyException();
        assertThatCode(() -> TaskSpecValidator.validate(withLockingMode(" NONE ")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("快照加锁模式只允许 Debezium 支持的值")
    void rejectsUnknownSnapshotLockingMode() {
        assertThat(problemsOf(withLockingMode("no-lock")))
                .anyMatch(problem -> problem.contains("snapshot.locking.mode"));
    }

    private static TaskSpec withLockingMode(String mode) {
        TaskSpec base = valid();
        MySqlSource source = base.source();
        MySqlSource updated = new MySqlSource(
                source.hostname(), source.port(), source.database(), source.username(), source.password(),
                source.tables(), source.serverId(), source.serverTimeZone(), source.jdbcProperties(), mode);
        return new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                updated, base.sink(), base.routes(), base.transforms());
    }

    @Test
    @DisplayName("空 TaskSpec 给出明确错误")
    void rejectsNull() {
        assertThatThrownBy(() -> TaskSpecValidator.validate(null))
                .isInstanceOf(TaskSpecException.class)
                .hasMessageContaining("不能为空");
    }

    @Test
    @DisplayName("一次返回多个问题，而不是只报第一个")
    void collectsAllProblems() {
        List<String> problems = problemsOf(new TaskSpec(
                " ",
                0,
                "unknown",
                new MySqlSource("", 70000, "demo-db", "", null, List.of("orders"), "abc", "", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1"), "", null, "ods db", 0, true),
                null));

        assertThat(problems).hasSizeGreaterThanOrEqualTo(8);
        assertThat(problems).anyMatch(p -> p.contains("parallelism"));
        assertThat(problems).anyMatch(p -> p.contains("schema.change.behavior"));
        assertThat(problems).anyMatch(p -> p.contains("source.port"));
        assertThat(problems).anyMatch(p -> p.contains("source.database"));
        assertThat(problems).anyMatch(p -> p.contains("source.password"));
        assertThat(problems).anyMatch(p -> p.contains("server-id"));
        assertThat(problems).anyMatch(p -> p.contains("sink.fenodes"));
        assertThat(problems).anyMatch(p -> p.contains("sink.database"));
    }

    @Test
    @DisplayName("源表必须属于数据源声明的库")
    void rejectsCrossDatabaseTables() {
        TaskSpec spec = new TaskSpec("n", 1, "evolve",
                new MySqlSource("127.0.0.1", 3306, "demo", "reader", "pwd",
                        List.of("other.orders"), "5400-5404", "UTC", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true),
                null);

        assertThat(problemsOf(spec)).anyMatch(p -> p.contains("只允许当前数据源的库"));
    }

    @Test
    @DisplayName("route 覆盖不全、重复目标表都被拦截")
    void rejectsIncompleteOrDuplicateRoutes() {
        TaskSpec missingRoute = new TaskSpec("n", 1, "evolve",
                new MySqlSource("127.0.0.1", 3306, "demo", "reader", "pwd",
                        List.of("demo.orders", "demo.users"), "5400-5404", "UTC", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true),
                List.of(new TableRoute("demo.orders", "ods.orders")));

        assertThat(problemsOf(missingRoute)).anyMatch(p -> p.contains("缺少 route"));

        TaskSpec duplicateSink = new TaskSpec("n", 1, "evolve",
                new MySqlSource("127.0.0.1", 3306, "demo", "reader", "pwd",
                        List.of("demo.orders", "demo.users"), "5400-5404", "UTC", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true),
                List.of(
                        new TableRoute("demo.orders", "ods.same"),
                        new TableRoute("demo.users", "ods.same")));

        assertThat(problemsOf(duplicateSink)).anyMatch(p -> p.contains("重复"));
    }

    @Test
    @DisplayName("toString 不泄露密码（日志安全）")
    void toStringRedactsPassword() {
        String text = valid().toString();

        assertThat(text).contains("password=***");
        assertThat(text).doesNotContain("pwd");
    }

    @Test
    @DisplayName("字段映射：表不在 source.tables、目标列重复、空映射都被拦截")
    void rejectsInvalidTransforms() {
        TaskSpec wrongTable = withTransforms(List.of(new TableTransform("other.orders",
                List.of(new ColumnProjection("id", "id")))));
        assertThat(problemsOf(wrongTable)).anyMatch(p -> p.contains("不在 source.tables"));

        TaskSpec duplicateSink = withTransforms(List.of(new TableTransform("demo.orders",
                List.of(new ColumnProjection("id", "c1"), new ColumnProjection("order_no", "c1")))));
        assertThat(problemsOf(duplicateSink)).anyMatch(p -> p.contains("目标列重复"));

        TaskSpec duplicateSource = withTransforms(List.of(new TableTransform("demo.orders",
                List.of(new ColumnProjection("id", "a"), new ColumnProjection("id", "b")))));
        assertThat(problemsOf(duplicateSource)).anyMatch(p -> p.contains("源列重复"));

        TaskSpec emptyColumns = withTransforms(List.of(new TableTransform("demo.orders", List.of())));
        assertThat(problemsOf(emptyColumns)).anyMatch(p -> p.contains("列映射不能为空"));

        TaskSpec badIdentifier = withTransforms(List.of(new TableTransform("demo.orders",
                List.of(new ColumnProjection("id;drop", "id")))));
        assertThat(problemsOf(badIdentifier)).anyMatch(p -> p.contains("列名不合法"));
    }

    private static TaskSpec withTransforms(List<TableTransform> transforms) {
        TaskSpec base = valid();
        return new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                base.source(), base.sink(), base.routes(), transforms);
    }

    @Test
    @DisplayName("B05：sequenceColumn 不在目标列映射里时报错（Doris 收不到该列，保护会失效）")
    void rejectsSequenceColumnNotMapped() {
        TaskSpec base = valid();
        TaskSpec spec = new TaskSpec(
                base.name(), base.parallelism(), base.schemaChangeBehavior(), base.source(),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true, "updated_at"),
                base.routes(),
                List.of(new TableTransform("demo.orders",
                        List.of(new ColumnProjection("id", "id")))));

        assertThatThrownBy(() -> TaskSpecValidator.validate(spec))
                .isInstanceOf(TaskSpecException.class)
                .hasMessageContaining("不在字段映射的目标列里");
    }

    @Test
    @DisplayName("B05：sequenceColumn 标识符非法时报错")
    void rejectsInvalidSequenceColumn() {
        TaskSpec base = valid();
        TaskSpec spec = new TaskSpec(
                base.name(), base.parallelism(), base.schemaChangeBehavior(), base.source(),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "pwd", "ods", 1, true, "ver) --"),
                base.routes());

        assertThatThrownBy(() -> TaskSpecValidator.validate(spec))
                .isInstanceOf(TaskSpecException.class)
                .hasMessageContaining("sequenceColumn");
    }

    /** 带 sequence 列的合法 spec（其余与 valid() 一致）。 */
    private static TaskSpec withSequence(String column, List<TableTransform> transforms) {
        TaskSpec base = valid();
        return new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                base.source(),
                new DorisSink(base.sink().fenodes(), base.sink().username(),
                        base.sink().password(), base.sink().database(),
                        base.sink().replicationNum(), base.sink().lightSchemaChange(),
                        column, base.sink().sinkProperties()),
                base.routes(),
                transforms);
    }

    @Test
    @DisplayName("全列直通的 sequence 列必须被接受（2026-12-11 真机误拒）")
    void acceptsSequenceColumnOnPassthroughTask() {
        // 无 transform = 全列直通：该列一定会被写入，不能判成"不在映射里"
        assertThatCode(() -> TaskSpecValidator.validate(withSequence("ver", null)))
                .as("全列直通是最常见配置，误拒会让用户没法用 sequence 列")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("transform 存在但列清单为空（全列直通）时 sequence 列同样被接受")
    void acceptsSequenceColumnWhenTransformHasNoExplicitColumns() {
        List<TableTransform> passthrough = List.of(
                new TableTransform("demo.orders", List.of(), List.of(), "`qty` > 0"));

        assertThatCode(() -> TaskSpecValidator.validate(withSequence("ver", passthrough)))
                .doesNotThrowAnyException();
    }
}
