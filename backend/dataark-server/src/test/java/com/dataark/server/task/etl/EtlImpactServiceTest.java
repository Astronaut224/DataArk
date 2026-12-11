package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 影响预览的**结论判定**（P5）。
 *
 * <p>为什么单独钉这个纯函数：收紧过滤条件在界面上只是改个数字，实际动作是删除目标端既有行。
 * 一旦"会删多少行"算错或把"估不出来"说成"没影响"，用户就会按下保存并丢数据。
 */
class EtlImpactServiceTest {

    @Test
    @DisplayName("收紧过滤：目标端多余的行会被删 → DANGER 并给出具体条数")
    void tighteningFilterIsDangerous() {
        // 源 1000 行（过滤后 200），目标现有 900 行 → 预计删 700
        EtlImpactService.ImpactView view = EtlImpactService.decide(1000, 200, 900, "(`qty` > 100)");

        assertThat(view.risk()).isEqualTo("DANGER");
        assertThat(view.estimatedDeleted()).isEqualTo(700);
        assertThat(view.filteredOutRows()).isEqualTo(800);
        assertThat(view.estimated()).isTrue();
        assertThat(view.message()).contains("700").contains("不可回滚");
    }

    @Test
    @DisplayName("过滤只是未来少同步：目标行数与预期一致 → WARN，明确说不会删")
    void filteredButNoDeletion() {
        EtlImpactService.ImpactView view = EtlImpactService.decide(1000, 200, 200, "(`qty` > 100)");

        assertThat(view.risk()).isEqualTo("WARN");
        assertThat(view.estimatedDeleted()).isZero();
        assertThat(view.filteredOutRows()).isEqualTo(800);
        assertThat(view.message()).contains("预计不会删除数据");
    }

    @Test
    @DisplayName("没有过滤条件 → NONE（不排除任何行）")
    void noFilterIsNone() {
        EtlImpactService.ImpactView view = EtlImpactService.decide(500, 500, 500, null);

        assertThat(view.risk()).isEqualTo("NONE");
        assertThat(view.filteredOutRows()).isZero();
        assertThat(view.estimatedDeleted()).isZero();
    }

    @Test
    @DisplayName("计数失败时必须是「未估算」，绝不能显示成没有影响")
    void unknownWhenCountsFail() {
        EtlImpactService.ImpactView view = EtlImpactService.decide(-1, -1, -1, "(`qty` > 0)");

        assertThat(view.estimated()).isFalse();
        assertThat(view.risk()).isEqualTo("UNKNOWN");
        assertThat(view.message()).contains("不代表没有影响");
    }

    @Test
    @DisplayName("表名引用：库表两段各自加反引号，反引号自身转义")
    void quotesQualifiedTable() {
        assertThat(EtlImpactService.quoteQualified("shop.orders")).isEqualTo("`shop`.`orders`");
        assertThat(EtlImpactService.quoteQualified("orders")).isEqualTo("`orders`");
        assertThat(EtlImpactService.quoteQualified("db.we`ird")).isEqualTo("`db`.`we``ird`");
    }
}
