package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 首期类型解析：MySQL 与 Doris 3.x 的 DECIMAL 存储别名归一为 Flink DECIMAL(p,s)。 */
class FlinkSqlTypeTest {

    @Test
    @DisplayName("Doris decimalv3(p, s) 与 MySQL decimal(p,s) 解析为同一首期类型")
    void parsesDecimalStorageAliases() {
        assertThat(FlinkSqlType.parse("decimal(12,2)")).isEqualTo(FlinkSqlType.ofDecimal(12, 2));
        assertThat(FlinkSqlType.parse("decimalv3(12, 2)")).isEqualTo(FlinkSqlType.ofDecimal(12, 2));
        assertThat(FlinkSqlType.parse("DECIMALV2(18, 4)")).isEqualTo(FlinkSqlType.ofDecimal(18, 4));
        assertThat(FlinkSqlType.parse("decimalv3(12, 2)").sqlType()).isEqualTo("DECIMAL(12,2)");
    }

    @Test
    @DisplayName("未开放类型/非法精度仍不被误解析")
    void rejectsUnsupportedAndInvalidTypes() {
        assertThat(FlinkSqlType.parse("datetime")).isNull();
        assertThat(FlinkSqlType.parse("decimalv3(39, 2)")).isNull();
        assertThat(FlinkSqlType.parse("decimalv3(12, 13)")).isNull();
    }
}
