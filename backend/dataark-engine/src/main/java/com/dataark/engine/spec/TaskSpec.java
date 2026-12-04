package com.dataark.engine.spec;

import java.util.List;

/**
 * 一次同步任务的可执行描述（提交给 Flink CDC 的最小契约）。
 *
 * <p>本对象是「版本不可变」的载体：同一 TaskSpec 生成同一份 YAML（不含随机量），
 * 便于审计与复现。密码属于运行时输入，不落库、不打印。
 *
 * @param name                 pipeline 名称（写入 Flink job name）
 * @param parallelism          并行度
 * @param schemaChangeBehavior schema.change.behavior：evolve / lenient / ignore / exception
 * @param routes               可选；为空时按 {@code source.tables + sink.database} 自动推导
 * @param transforms           字段/列映射（Flink CDC 3.x {@code transform}）；为空表示全列直通
 */
public record TaskSpec(
        String name,
        int parallelism,
        String schemaChangeBehavior,
        MySqlSource source,
        DorisSink sink,
        List<TableRoute> routes,
        List<TableTransform> transforms) {

    /** 兼容构造：无字段映射时使用。 */
    public TaskSpec(
            String name,
            int parallelism,
            String schemaChangeBehavior,
            MySqlSource source,
            DorisSink sink,
            List<TableRoute> routes) {
        this(name, parallelism, schemaChangeBehavior, source, sink, routes, List.of());
    }

    public TaskSpec {
        routes = routes == null ? List.of() : List.copyOf(routes);
        transforms = transforms == null ? List.of() : List.copyOf(transforms);
    }

    /** 替换 transform 列表（其余不变）；用于省略冗余投影，见 {@link TableTransforms}。 */
    public TaskSpec withTransforms(List<TableTransform> transforms) {
        return new TaskSpec(name, parallelism, schemaChangeBehavior, source, sink, routes, transforms);
    }

    @Override
    public String toString() {
        return "TaskSpec[name=" + name + ", parallelism=" + parallelism
                + ", schemaChangeBehavior=" + schemaChangeBehavior
                + ", source=" + source + ", sink=" + sink + ", routes=" + routes
                + ", transforms=" + transforms.size() + "]";
    }
}
