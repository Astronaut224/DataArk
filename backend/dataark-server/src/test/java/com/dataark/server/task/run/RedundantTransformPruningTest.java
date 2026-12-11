package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.ComputedColumn;
import com.dataark.engine.spec.TableTransform;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 「全列直通省略 projection」的**边界**：只允许纯列直通被省略。
 *
 * <p>2026-12-11 真机事故：ETL 任务（全列 + 计算列）被判成"冗余投影"整条丢弃，
 * 计算列随之消失，作业 RUNNING、Doris 照常写入、那几列永远 NULL，平台无任何报错。
 * 这个判定是那条链路的最后一道闸门，所以单独钉住。
 */
class RedundantTransformPruningTest {

    private static List<ColumnProjection> identityColumns() {
        return List.of(new ColumnProjection("id", "id"), new ColumnProjection("amount", "amount"));
    }

    @Test
    @DisplayName("纯列直通：可以省略 projection")
    void pureIdentityIsPrunable() {
        TableTransform transform = new TableTransform("demo.orders", identityColumns());
        assertThat(TaskRunService.isPureIdentityProjection(transform)).isTrue();
    }

    @Test
    @DisplayName("全列 + 计算列：**不能**省略，否则计算列静默变成 NULL")
    void computedColumnsMakeItNonRedundant() {
        TableTransform transform = new TableTransform("demo.orders", identityColumns(),
                List.of(new ComputedColumn("c_amount", "(amount / 2)", "(amount / 2)")), null);
        assertThat(TaskRunService.isPureIdentityProjection(transform)).isFalse();
    }

    @Test
    @DisplayName("全列 + 过滤条件：不能省略，否则行过滤失效（等于同步全部行）")
    void filterMakesItNonRedundant() {
        TableTransform transform = new TableTransform("demo.orders", identityColumns(),
                List.of(), "(qty > 0)");
        assertThat(TaskRunService.isPureIdentityProjection(transform)).isFalse();
    }

    @Test
    @DisplayName("列改名（非直通）本来就保留：不算纯直通")
    void renamedColumnIsNotIdentity() {
        TableTransform transform = new TableTransform("demo.orders",
                List.of(new ColumnProjection("order_no", "order_code")));
        assertThat(TaskRunService.isPureIdentityProjection(transform)).isTrue();
        // 上面为 true 只表示"没有计算列/过滤"，是否真的全列直通由
        // TableTransforms.isIdentityAndComplete 另判——两处条件必须同时成立才会裁剪。
        assertThat(transform.hasRenamedColumn()).isTrue();
    }
}
