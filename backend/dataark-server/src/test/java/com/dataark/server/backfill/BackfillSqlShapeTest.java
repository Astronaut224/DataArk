package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.backfill.source.BackfillSourceReader;
import com.dataark.server.backfill.source.BackfillSourceReader.ColumnPair;
import com.dataark.server.backfill.source.BackfillSourceReader.ComputedColumn;
import com.dataark.server.backfill.source.BackfillSourceReader.ShardReadRequest;
import com.dataark.server.backfill.source.JdbcBackfillSourceReader;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 补数 SQL 的生成契约（P3）。
 *
 * <p>守两件事：
 * <ol>
 *   <li><b>非 ETL 路径逐字符不变</b>：旧任务补数行为不允许因为引入 ETL 而漂移；</li>
 *   <li><b>ETL 路径的谓词顺序与括号</b>：分片条件必须在最前（走索引），filter 整体加括号，
 *       避免 {@code A OR B AND C} 这类优先级歧义。</li>
 * </ol>
 */
class BackfillSqlShapeTest {

    private static ShardReadRequest request(List<ComputedColumn> computed, String filter) {
        return new ShardReadRequest("jdbc:mysql://127.0.0.1:3306/shop", "u", "p", "shop", "orders",
                "id >= 0 AND id < 1000", "id",
                List.of(new ColumnPair("id", "id"), new ColumnPair("amount", "amount")),
                computed, filter, 500);
    }

    @Test
    @DisplayName("非 ETL：谓词只有分片条件本身（不加多余的 AND）")
    void legacyPredicateUnchanged() {
        ShardReadRequest legacy = new ShardReadRequest("jdbc:mysql://h:3306/shop", "u", "p", "shop",
                "orders", "id >= 0 AND id < 1000", "id",
                List.of(new ColumnPair("id", "id")), 500);

        assertThat(legacy.hasEtl()).isFalse();
        assertThat(JdbcBackfillSourceReader.predicate(legacy)).isEqualTo("(id >= 0 AND id < 1000)");
    }

    @Test
    @DisplayName("ETL：分片谓词在前、filter 整体加括号")
    void etlPredicateOrderAndParentheses() {
        ShardReadRequest etl = request(List.of(new ComputedColumn("c_amount", "ROUND(amount / 2, 2)")),
                "qty > 0 OR status = 'PAID'");

        assertThat(etl.hasEtl()).isTrue();
        assertThat(JdbcBackfillSourceReader.predicate(etl))
                .isEqualTo("(id >= 0 AND id < 1000) AND (qty > 0 OR status = 'PAID')");
    }

    @Test
    @DisplayName("兼容构造器：ETL 字段为空，等价于改造前的请求")
    void compatConstructorKeepsEtlOff() {
        ShardReadRequest compat = new ShardReadRequest("jdbc:mysql://h:3306/shop", "u", "p", "shop",
                "orders", "id < 10", "id", List.of(new ColumnPair("id", "id")), 100);

        assertThat(compat.computedColumns()).isEmpty();
        assertThat(compat.filterText()).isNull();
        assertThat(compat.hasEtl()).isFalse();
    }
}
