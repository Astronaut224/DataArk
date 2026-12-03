package com.dataark.migrator;

import java.util.List;

/**
 * Kettle 文件的只读模型。
 *
 * <p>刻意只保留「迁移到载数方舟需要的信息」：连接、步骤、跳线。
 * <b>不保留</b>任何可执行内容（脚本、命令行），解析完就丢弃——不执行是底线，不保存也更安全。
 */
public final class KettleModel {

    private KettleModel() {
    }

    /** 文件类型：只有这两种被接受。 */
    public enum Kind {
        TRANSFORMATION,
        JOB
    }

    /**
     * 数据库连接（Kettle {@code <connection>}）。
     *
     * @param type      Kettle 的连接类型，如 MYSQL / GENERIC
     * @param host      主机（用于匹配平台数据源）
     * @param database  库名
     */
    public record Connection(
            String name,
            String type,
            String host,
            String port,
            String database,
            String username) {
    }

    /**
     * 一个步骤（Kettle {@code <step>}）。
     *
     * @param type        Kettle 步骤类型（如 TableInput / TableOutput / InsertUpdate / JavaScript）
     * @param sql         TableInput 的 SQL（仅用于**分析列与表名**，绝不执行）
     * @param table       TableOutput / InsertUpdate 的目标表
     * @param fieldMap    目标列 ← 流字段 的映射（TableOutput / InsertUpdate 的 {@code <field>}）
     */
    public record Step(
            String name,
            String type,
            String connection,
            String sql,
            String table,
            List<FieldMap> fieldMap) {
    }

    /** 目标列 ← 流字段。 */
    public record FieldMap(String sinkColumn, String streamField) {
    }

    /** 跳线（用于报告链路结构，本阶段不做自动编排）。 */
    public record Hop(String from, String to) {
    }

    /**
     * 解析结果。
     *
     * @param steps      全部步骤（含不支持的类型，由分析器分类）
     * @param connections 全部连接
     */
    public record KettleFile(
            Kind kind,
            String name,
            String description,
            List<Connection> connections,
            List<Step> steps,
            List<Hop> hops) {
    }
}
