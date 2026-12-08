package com.dataark.server.repair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 删除 SQL 构造的单元测试（B29）。
 *
 * <p>这条链路的注入面只有两个：**标识符**与**键值**。所以这里逐条钉住：
 * 标识符必须过白名单再打反引号；键值必须能被解析成整数（解析后重新生成字面量，
 * 而不是把用户输入原样拼进去）。
 */
class JdbcDorisRowDeleterTest {

    @Test
    @DisplayName("单键：IN 列表，值全部是重生成的整数")
    void buildsInListForSingleKey() {
        String sql = JdbcDorisRowDeleter.buildDelete(
                "ods.orders", List.of("id"), List.of(List.of("2"), List.of("3")));

        assertThat(sql).isEqualTo("DELETE FROM `ods`.`orders` WHERE `id` IN (2, 3)");
    }

    @Test
    @DisplayName("组合键：按 (a = x AND b = y) 展开，不依赖元组 IN")
    void buildsOrExpansionForCompositeKey() {
        String sql = JdbcDorisRowDeleter.buildDelete(
                "ods.orders", List.of("a", "b"), List.of(List.of("1", "10"), List.of("2", "20")));

        assertThat(sql).isEqualTo(
                "DELETE FROM `ods`.`orders` WHERE (`a` = 1 AND `b` = 10) OR (`a` = 2 AND `b` = 20)");
    }

    @Test
    @DisplayName("键值不是整数 → 拒绝（非整数主键的转义规则属 B28，未关闭）")
    void rejectsNonIntegerKey() {
        assertThatThrownBy(() -> JdbcDorisRowDeleter.buildDelete(
                "ods.orders", List.of("id"), List.of(List.of("1; DROP TABLE ods.orders"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是整数");
    }

    @Test
    @DisplayName("标识符含非法字符 → 拒绝（反引号/分号一律不接受）")
    void rejectsIllegalIdentifier() {
        assertThatThrownBy(() -> JdbcDorisRowDeleter.buildDelete(
                "ods.orders", List.of("id`; --"), List.of(List.of("1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是合法标识符");
    }

    @Test
    @DisplayName("键值数量与键列数不一致 → 拒绝")
    void rejectsKeyArityMismatch() {
        assertThatThrownBy(() -> JdbcDorisRowDeleter.buildDelete(
                "ods.orders", List.of("a", "b"), List.of(List.of("1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("键值数量与键列不一致");
    }

    @Test
    @DisplayName("B68：计数语句与删除语句共用同一套 WHERE（条件必须逐字一致）")
    void countAndDeleteShareTheSamePredicate() {
        List<List<String>> keys = List.of(List.of("2"), List.of("3"));

        String delete = JdbcDorisRowDeleter.buildDelete("ods.orders", List.of("id"), keys);
        String count = JdbcDorisRowDeleter.buildCount("ods.orders", List.of("id"), keys);

        assertThat(delete).isEqualTo("DELETE FROM `ods`.`orders` WHERE `id` IN (2, 3)");
        assertThat(count).isEqualTo("SELECT COUNT(*) FROM `ods`.`orders` WHERE `id` IN (2, 3)");
        assertThat(count.substring(count.indexOf("WHERE ")))
                .isEqualTo(delete.substring(delete.indexOf("WHERE ")));
    }

    @Test
    @DisplayName("B68：组合键的计数语句同样按 (a = x AND b = y) OR (...) 展开")
    void countUsesOrExpansionForCompositeKey() {
        String count = JdbcDorisRowDeleter.buildCount(
                "ods.orders", List.of("a", "b"), List.of(List.of("1", "10")));

        assertThat(count).isEqualTo(
                "SELECT COUNT(*) FROM `ods`.`orders` WHERE (`a` = 1 AND `b` = 10)");
    }

    @Test
    @DisplayName("B68：空键列 / 空键值 → 拒绝（绝不能生成没有筛选条件的删除语句）")
    void rejectsEmptyKeysAndEmptyChunk() {
        assertThatThrownBy(() -> JdbcDorisRowDeleter.buildWhere(List.of(), List.of(List.of("1"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("键列为空");
        assertThatThrownBy(() -> JdbcDorisRowDeleter.buildWhere(List.of("id"), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("键值为空");
    }

    @Test
    @DisplayName("B68：只有 MoW 且未开 light delete 才敢相信影响行数；未知一律走计数")
    void affectedRowsAreTrustedOnlyForMergeOnWrite() {
        String mow = ddl(true, false);
        String nonMow = ddl(false, false);
        String lightDelete = ddl(true, true);
        String unknown = "CREATE TABLE t (`id` int) ENGINE=OLAP UNIQUE KEY(`id`) "
                + "PROPERTIES (\"replication_num\" = \"1\")";

        assertThat(JdbcDorisRowDeleter.affectedRowsReliable(mow)).isTrue();
        assertThat(JdbcDorisRowDeleter.affectedRowsReliable(nonMow)).isFalse();
        assertThat(JdbcDorisRowDeleter.affectedRowsReliable(lightDelete)).isFalse();
        assertThat(JdbcDorisRowDeleter.affectedRowsReliable(unknown)).isFalse();
        assertThat(JdbcDorisRowDeleter.affectedRowsReliable(null)).isFalse();
    }

    /** 真实 Doris 3.1.4 的 DDL 形状（属性会被显式写出）。 */
    private static String ddl(boolean mergeOnWrite, boolean lightDelete) {
        return "CREATE TABLE `ods`.`orders` (`id` int NOT NULL, `v` varchar(8) NULL) ENGINE=OLAP "
                + "UNIQUE KEY(`id`) DISTRIBUTED BY HASH(`id`) BUCKETS 1 PROPERTIES ("
                + "\"replication_allocation\" = \"tag.location.default: 1\", "
                + "\"enable_unique_key_merge_on_write\" = \"" + mergeOnWrite + "\", "
                + "\"enable_mow_light_delete\" = \"" + lightDelete + "\");";
    }
}
