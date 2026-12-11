package com.dataark.engine.etl;

import java.util.List;

/**
 * L4：用 **Flink CDC 自己的解析器 + 编译器**，在**不提交作业**的前提下判断表达式能否被编译执行。
 *
 * <p>为什么必须有这一层：实测（ETL-PLAN §5.1.1）表明 MySQL 认为合法的表达式，
 * CDC 3.7 会在**运行期** Janino 编译失败（{@code DECIMAL * INT}、字面量 {@code 1.06}），
 * 而提交阶段完全不报错、作业照常创建后进 RESTARTING 循环。**L3（源库试算）通过 ≠ L4 通过。**
 *
 * <p>本接口刻意保留"不可用"状态：部署环境没有 CDC 依赖时，结论是"未校验"，
 * 不能静默当成通过（见 {@link L4Result}）。
 */
public interface L4Validator {

    /**
     * 校验一张表的整条 projection。
     *
     * @param projection 渲染好的 CDC 投影文本（每项形如 {@code 表达式 AS 列名}）
     * @param sourceColumns 源表列（CDC 解析表达式需要知道列类型）
     */
    L4Result validateProjection(List<ProjectionItem> projection, List<EtlColumn> sourceColumns);

    /**
     * 投影里的一项：CDC 文本 + 目标列（名字与类型用于构造编译参数）。
     *
     * @param cdcText    CDC 侧表达式文本（例如 {@code ROUND(a / b, 2)}）
     * @param outputName 目标列名
     * @param outputType 目标列在**源端推断**出的类型（不是 Doris 的表类型）
     */
    record ProjectionItem(String cdcText, String outputName, SqlType outputType) {
    }

    /** 环境没有 CDC 依赖时的实现：一律返回"不可用"，绝不返回通过。 */
    static L4Validator unavailable() {
        return (projection, sourceColumns) ->
                L4Result.unavailable("未配置 Flink CDC 依赖目录，无法执行 L4 校验");
    }
}
