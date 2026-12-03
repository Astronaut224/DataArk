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
}
