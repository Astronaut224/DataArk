package com.dataark.server.metadata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DorisDefinitionParserTest {

    @Test
    @DisplayName("UNIQUE KEY 表：解析 Key 列、分桶与副本数")
    void parsesUniqueKeyModel() {
        String ddl = """
                CREATE TABLE `demo`.`tbl_detailmasterlog` (
                  `STRCALLSERIALNO` varchar(64) NOT NULL COMMENT '流水号',
                  `DTCALLSTARTTIME` datetime NOT NULL COMMENT '开始时间',
                  `DTCALLENDTIME` datetime NULL COMMENT '结束时间'
                ) ENGINE=OLAP
                UNIQUE KEY(`STRCALLSERIALNO`, `DTCALLSTARTTIME`)
                COMMENT '通话明细'
                DISTRIBUTED BY HASH(`STRCALLSERIALNO`) BUCKETS 10
                PROPERTIES (
                "replication_allocation" = "tag.location.default: 1",
                "replication_num" = "1"
                )
                """;

        Optional<DorisKeyModel> parsed = DorisDefinitionParser.parse(ddl);

        assertThat(parsed).isPresent();
        DorisKeyModel model = parsed.orElseThrow();
        assertThat(model.type()).isEqualTo("UNIQUE");
        assertThat(model.keyColumns()).containsExactly("STRCALLSERIALNO", "DTCALLSTARTTIME");
        assertThat(model.distributionColumns()).containsExactly("STRCALLSERIALNO");
        assertThat(model.buckets()).isEqualTo(10);
        assertThat(model.replicationNum()).isEqualTo(1);
    }

    @Test
    @DisplayName("DUPLICATE KEY 表：无分桶信息时字段为空")
    void parsesDuplicateKeyWithoutDistribution() {
        String ddl = """
                CREATE TABLE `demo`.`tbl_log` (
                  `id` bigint NOT NULL,
                  `msg` varchar(255) NULL
                ) ENGINE=OLAP
                DUPLICATE KEY(`id`)
                COMMENT '日志'
                """;

        DorisKeyModel model = DorisDefinitionParser.parse(ddl).orElseThrow();

        assertThat(model.type()).isEqualTo("DUPLICATE");
        assertThat(model.keyColumns()).containsExactly("id");
        assertThat(model.distributionColumns()).isEmpty();
        assertThat(model.buckets()).isNull();
        assertThat(model.replicationNum()).isNull();
    }

    @Test
    @DisplayName("AGGREGATE KEY 表：识别聚合模型")
    void parsesAggregateKey() {
        String ddl = """
                CREATE TABLE `demo`.`tbl_stat` (
                  `dt` date NOT NULL,
                  `cnt` bigint SUM
                ) ENGINE=OLAP
                AGGREGATE KEY(`dt`)
                DISTRIBUTED BY HASH(`dt`) BUCKETS 3
                """;

        DorisKeyModel model = DorisDefinitionParser.parse(ddl).orElseThrow();

        assertThat(model.type()).isEqualTo("AGGREGATE");
        assertThat(model.keyColumns()).containsExactly("dt");
        assertThat(model.buckets()).isEqualTo(3);
    }

    @Test
    @DisplayName("非 OLAP DDL（如视图/普通表）返回空，不强行编造 Key 模型")
    void returnsEmptyForNonOlapDdl() {
        assertThat(DorisDefinitionParser.parse("CREATE VIEW v AS SELECT 1")).isEmpty();
        assertThat(DorisDefinitionParser.parse("")).isEmpty();
        assertThat(DorisDefinitionParser.parse(null)).isEmpty();
    }

    @Test
    @DisplayName("Key 列中的反引号与空白被清理")
    void cleansColumnNames() {
        String ddl = "CREATE TABLE t (`a` int) ENGINE=OLAP UNIQUE KEY( `a` , `b` )";

        DorisKeyModel model = DorisDefinitionParser.parse(ddl).orElseThrow();

        assertThat(model.keyColumns()).containsExactly("a", "b");
    }

    @Test
    @DisplayName("B68：解析 merge-on-write 与 light delete（DDL 样例取自真实 Doris 3.1.4）")
    void parsesDeleteCountProperties() {
        // 真实 3.1.4 的 SHOW CREATE TABLE 会把默认值也显式写出来（默认 true / false）
        String mowDefault = """
                CREATE TABLE `ark_mow`.`t_mow_default` (
                  `id` int NOT NULL,
                  `v` varchar(8) NULL
                ) ENGINE=OLAP
                UNIQUE KEY(`id`)
                DISTRIBUTED BY HASH(`id`) BUCKETS 1
                PROPERTIES (
                "replication_allocation" = "tag.location.default: 1",
                "enable_unique_key_merge_on_write" = "true",
                "enable_mow_light_delete" = "false"
                );
                """;
        DorisKeyModel model = DorisDefinitionParser.parse(mowDefault).orElseThrow();
        assertThat(model.mergeOnWrite()).isTrue();
        assertThat(model.mowLightDelete()).isFalse();
        assertThat(model.deleteAffectedRowsReliable()).isTrue();
        assertThat(model.deleteCountKnownUnreliable()).isFalse();

        String nonMow = mowDefault
                .replace("\"enable_unique_key_merge_on_write\" = \"true\"",
                        "\"enable_unique_key_merge_on_write\" = \"false\"");
        DorisKeyModel nonMowModel = DorisDefinitionParser.parse(nonMow).orElseThrow();
        assertThat(nonMowModel.mergeOnWrite()).isFalse();
        assertThat(nonMowModel.deleteAffectedRowsReliable()).isFalse();
        assertThat(nonMowModel.deleteCountKnownUnreliable()).isTrue();

        String lightDelete = mowDefault.replace(
                "\"enable_mow_light_delete\" = \"false\"", "\"enable_mow_light_delete\" = \"true\"");
        DorisKeyModel lightModel = DorisDefinitionParser.parse(lightDelete).orElseThrow();
        assertThat(lightModel.mowLightDelete()).isTrue();
        assertThat(lightModel.deleteAffectedRowsReliable()).isFalse();
        assertThat(lightModel.deleteCountKnownUnreliable()).isTrue();
    }

    @Test
    @DisplayName("B68：属性缺失是「未知」而不是 false（不能把老版本误判成非 MoW）")
    void absentPropertiesStayUnknown() {
        String ddl = "CREATE TABLE t (`id` int) ENGINE=OLAP UNIQUE KEY(`id`) "
                + "PROPERTIES (\"replication_num\" = \"1\")";

        DorisKeyModel model = DorisDefinitionParser.parse(ddl).orElseThrow();

        assertThat(model.mergeOnWrite()).isNull();
        assertThat(model.mowLightDelete()).isNull();
        // 未知时删除要按「不可信」走计数（宁可多查一次），但体检不告警
        assertThat(model.deleteAffectedRowsReliable()).isFalse();
        assertThat(model.deleteCountKnownUnreliable()).isFalse();
    }
}
