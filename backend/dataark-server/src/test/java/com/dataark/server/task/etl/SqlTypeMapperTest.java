package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.engine.etl.SqlType;
import com.dataark.server.metadata.ColumnInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 列类型映射：**目标端（Doris）的 DECIMAL 写法必须认**。
 *
 * <p>为什么单独钉住：2026-12-11 真机联调时发现，Doris 3.x 的
 * {@code information_schema.columns.COLUMN_TYPE} 给的是 {@code decimalv3(20, 6)}
 * （带 v3 后缀、逗号后还有空格），而映射只认 MySQL 的 {@code decimal(20,6)}。
 * 结果是 DECIMAL 计算列被判成"不支持的类型"，校验器随后报
 * 「计算列在目标表里不存在」——列明明在，文案把人往"手工建列"上带。
 */
class SqlTypeMapperTest {

    private static ColumnInfo column(String name, String dataType) {
        return new ColumnInfo(name, dataType, true, null, "", "", 1);
    }

    @Test
    @DisplayName("Doris 3.x：decimalv3(20, 6) 必须映射成 DECIMAL(20,6)（逗号后带空格）")
    void dorisDecimalV3WithSpace() {
        SqlType type = SqlTypeMapper.toSqlType("c_amount", "decimalv3(20, 6)");
        assertThat(type.kind()).isEqualTo(SqlType.Kind.DECIMAL);
        assertThat(type.precision()).isEqualTo(20);
        assertThat(type.scale()).isEqualTo(6);
    }

    @Test
    @DisplayName("Doris 3.x：decimalv3 不带空格也要认")
    void dorisDecimalV3WithoutSpace() {
        SqlType type = SqlTypeMapper.toSqlType("amount", "decimalv3(12,4)");
        assertThat(type.precision()).isEqualTo(12);
        assertThat(type.scale()).isEqualTo(4);
    }

    @Test
    @DisplayName("MySQL 写法不受影响：decimal(12,4)")
    void mysqlDecimalStillWorks() {
        SqlType type = SqlTypeMapper.toSqlType("amount", "decimal(12,4)");
        assertThat(type.precision()).isEqualTo(12);
        assertThat(type.scale()).isEqualTo(4);
    }

    @Test
    @DisplayName("decimalv2 也认（Doris 旧写法）")
    void decimalV2() {
        assertThat(SqlTypeMapper.toSqlType("x", "decimalv2(10, 2)").precision()).isEqualTo(10);
    }

    @Test
    @DisplayName("精度超过 38 位仍按不支持处理（不悄悄放宽）")
    void precisionOver38StillRejected() {
        assertThatThrownBy(() -> SqlTypeMapper.toSqlType("big", "decimalv3(50, 6)"))
                .isInstanceOf(SqlTypeMapper.UnsupportedTypeException.class)
                .hasMessageContaining("38");
    }

    @Test
    @DisplayName("Doris 的 bigint(20) / varchar(32) 仍按原有规则映射")
    void dorisOtherTypes() {
        assertThat(SqlTypeMapper.toSqlType("c_qty_big", "bigint(20)").kind())
                .isEqualTo(SqlType.Kind.BIGINT);
        assertThat(SqlTypeMapper.toSqlType("c_upper", "varchar(32)").kind())
                .isEqualTo(SqlType.Kind.STRING);
    }

    @Test
    @DisplayName("列元信息可直接转成 EtlColumn（可空性一并带上）")
    void toEtlColumn() {
        assertThat(SqlTypeMapper.toEtlColumn(column("c_amount", "decimalv3(20, 6)")).nullable())
                .isTrue();
    }
}
