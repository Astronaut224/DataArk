package com.dataark.server.task.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 新建/修改任务的请求体（修改 = 产生新版本，全量替换语义）。
 *
 * @param tables 表映射与字段映射；字段映射为空表示全列直通
 */
public record SaveTaskRequest(
        @NotBlank(message = "任务名称不能为空")
        @Size(max = 100, message = "任务名称不能超过 100 字符")
        String name,

        @Size(max = 500, message = "描述不能超过 500 字符")
        String description,

        @NotBlank(message = "必须选择源数据源")
        String sourceDatasourceId,

        @NotBlank(message = "必须选择目标数据源")
        String sinkDatasourceId,

        @NotEmpty(message = "至少需要一张表映射")
        @Valid
        List<TableRouteRequest> tables,

        @Min(value = 1, message = "并行度最小为 1")
        @Max(value = 128, message = "并行度最大为 128")
        Integer parallelism,

        String schemaChangeBehavior,

        String serverId,
        String sequenceColumn,

        /**
         * 只同步部分列时是否开启 Doris 部分列更新（{@code partial_columns=true}）。
         *
         * <p>仅 UNIQUE KEY merge-on-write 表支持；不开启时，只写部分列会把未同步列覆盖成默认值。
         * 为空等同 false。
         */
        Boolean partialColumnUpdate,

        /**
         * 开启部分列更新时，是否已明确接受「删除是行级语义」这一影响。
         *
         * <p>**2026-12-12 更正**：删除本身**已经能传播**（把 {@code __DORIS_DELETE_SIGN__}
         * 加进 columns 白名单之后，参考场景 7/7、自建场景 8/8、回归矩阵 12/12 真机通过）。
         * 保留显式确认的理由变了：共享目标表下删除是**行级**语义，
         * 任一任务删掉某个键会连带删掉其它任务维护的列，必须让人先确认数据归属。
         */
        Boolean partialColumnDeleteAccepted,

        /**
         * 是否确认「接受与其它任务写同一张目标表的重叠列」。
         *
         * <p>存在重叠而未确认时保存被拒（ADR-0047）；勾选后保存成功并留审计。
         * 为空等同 false。
         */
        Boolean sharedTableWriteAcknowledged,

        /**
         * 是否启用实时 ETL（计算列 / 行过滤）。
         *
         * <p>为空等同 false：**旧任务与旧客户端天然是关闭的**，不需要重新配置。
         * 启用还需要服务端开关 {@code dataark.etl.enabled=true}，否则接口 403。
         */
        Boolean etlEnabled,

        /**
         * 执行模式：{@code SHARED}（默认）或 {@code DEDICATED}（每作业专属 JM+TM，S1 方案 A）。
         *
         * <p>为空等同 SHARED —— **旧任务与旧客户端不需要重新配置**（迁移风险为零）。
         * 选 DEDICATED 还需要服务端开启 {@code dataark.engine.dedicated.enabled}，否则提交会被明确拒绝。
         */
        String executionMode) {

    /** 兼容构造：不带 ETL 开关（旧客户端/测试）。 */
    public SaveTaskRequest(String name, String description, String sourceDatasourceId, String sinkDatasourceId,
                           List<TableRouteRequest> tables, Integer parallelism, String schemaChangeBehavior,
                           String serverId, String sequenceColumn, Boolean partialColumnUpdate,
                           Boolean sharedTableWriteAcknowledged) {
        this(name, description, sourceDatasourceId, sinkDatasourceId, tables, parallelism,
                schemaChangeBehavior, serverId, sequenceColumn, partialColumnUpdate,
                // 兼容构造不带"接受删除不传播"的确认：等价于**不接受**（安全默认）
                false,
                sharedTableWriteAcknowledged, false, null);
    }
}
