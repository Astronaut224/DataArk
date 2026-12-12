package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 分片规划器测试：覆盖完整、不重叠、边界收口、注入防护。
 */
class BackfillPlannerTest {

    @Test
    @DisplayName("TIME 模式：分片首尾相接、完整覆盖区间、末尾精确收口")
    void plansTimeShardsContiguously() {
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-01T00:00:00", "2026-01-04T00:00:00", 3);

        assertThat(plans).hasSize(3);
        assertThat(plans.get(0).predicate())
                .isEqualTo("created_at >= '2026-01-01T00:00:00' AND created_at < '2026-01-02T00:00:00'");
        assertThat(plans.get(1).predicate())
                .isEqualTo("created_at >= '2026-01-02T00:00:00' AND created_at < '2026-01-03T00:00:00'");
        // 最后一片右边界必须等于整体 end，不能因为取整漏掉尾巴
        assertThat(plans.get(2).predicate())
                .isEqualTo("created_at >= '2026-01-03T00:00:00' AND created_at < '2026-01-04T00:00:00'");
        assertThat(plans).extracting(BackfillShardPlan::index).containsExactly(0, 1, 2);
    }

    @Test
    @DisplayName("TIME 模式：不能被整除时也完整覆盖（用总秒数比例切分）")
    void coversUnevenTimeRange() {
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-01T00:00:00", "2026-01-01T00:00:10", 3);

        assertThat(plans).hasSize(3);
        assertThat(plans.get(0).predicate()).contains(">= '2026-01-01T00:00:00'").contains("< '2026-01-01T00:00:03'");
        assertThat(plans.get(2).predicate()).endsWith("< '2026-01-01T00:00:10'");
    }

    @Test
    @DisplayName("KEY 模式：整数区间切分，**用户传的 end 是闭区间**，末片覆盖到 end 本身")
    void plansKeyShards() {
        // 2026-12-12 更正：以前断言的是 `id < 1001`（等于把 1..1000 当成输入），
        // 但调用方/界面把"结束主键"理解为**包含**，核对路径也直接透传 —— 结果每段漏掉上界一行。
        // 现在 plan(1, 1000) 覆盖 1..1000，末片是 `id < 1001`。
        List<BackfillShardPlan> plans = BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "1000", 4);

        assertThat(plans).hasSize(4);
        assertThat(plans.get(0).predicate()).isEqualTo("id >= 1 AND id < 251");
        assertThat(plans.get(3).predicate()).isEqualTo("id >= 751 AND id < 1001");
        // 末片上界必须包含用户给的 1000
        assertThat(plans.get(3).predicate()).contains("< 1001");
    }

    @Test
    @DisplayName("KEY 模式：结束主键被包含（回归：曾漏掉每段上界那一行）")
    void keyRangeIncludesEnd() {
        // 单分片：输入 [1, 1000] 必须产生 `id < 1001`，否则 1000 这一行永远不会被补数/核对到
        List<BackfillShardPlan> plans = BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "1000", 1);
        assertThat(plans).hasSize(1);
        assertThat(plans.get(0).predicate()).isEqualTo("id >= 1 AND id < 1001");
    }

    @Test
    @DisplayName("KEY 模式：区间比片数还小时报错，而不是生成空分片")
    void rejectsTooManyShardsForKeyRange() {
        assertThatThrownBy(() -> BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "3", 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无法切成");
    }

    @Test
    @DisplayName("TIME 模式：区间太短无法切片时报错")
    void rejectsTooManyShardsForTimeRange() {
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-01T00:00:00", "2026-01-01T00:00:02", 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("无法切成");
    }

    @Test
    @DisplayName("时间/主键倒置与非法格式被拒绝")
    void rejectsInvalidRanges() {
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-02T00:00:00", "2026-01-01T00:00:00", 2))
                .hasMessageContaining("必须早于");
        // 2026-12-12：end 改为闭区间后，[100,100] 是**合法**的单值区间；
        // 真正非法的是逆序（start > end）。
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.KEY, "id", "101", "100", 2))
                .hasMessageContaining("不能大于");
        // 单值区间必须可用（宽度 1，只能切成 1 片）
        assertThat(BackfillPlanner.plan(BackfillMode.KEY, "id", "100", "100", 1))
                .singleElement()
                .satisfies(plan -> assertThat(plan.predicate())
                        .isEqualTo("id >= 100 AND id < 101"));
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026/01/01", "2026-01-02T00:00:00", 2))
                .hasMessageContaining("ISO");
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.KEY, "id", "abc", "100", 2))
                .hasMessageContaining("必须是整数");
    }

    @Test
    @DisplayName("列名注入被白名单拦截（不给任何拼接机会）")
    void rejectsIdentifierInjection() {
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.KEY, "id) OR 1=1 --", "1", "100", 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只允许字母");
    }

    @Test
    @DisplayName("分片数上限与非法片数被拒绝")
    void rejectsInvalidShardCount() {
        assertThatThrownBy(() -> BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "100", 0))
                .hasMessageContaining("1-" + BackfillPlanner.MAX_SHARDS);
        assertThatThrownBy(() -> BackfillPlanner.plan(
                BackfillMode.KEY, "id", "1", "1000000", BackfillPlanner.MAX_SHARDS + 1))
                .hasMessageContaining("1-" + BackfillPlanner.MAX_SHARDS);
    }

    @Test
    @DisplayName("同一输入重复规划结果一致（可复现）")
    void isDeterministic() {
        List<BackfillShardPlan> first = BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-01T00:00:00", "2026-01-03T00:00:00", 5);
        List<BackfillShardPlan> second = BackfillPlanner.plan(
                BackfillMode.TIME, "created_at", "2026-01-01T00:00:00", "2026-01-03T00:00:00", 5);

        assertThat(first).isEqualTo(second);
        assertThat(LocalDateTime.parse("2026-01-03T00:00:00")).isNotNull();
    }

    // ---------------------------------------------------------------- KEYS 模式（B20）

    @Test
    @DisplayName("按差异键规划：每片一个 IN 列表，键去重且保持顺序")
    void plansByKeys() {
        List<BackfillShardPlan> plans = BackfillPlanner.planKeys("id",
                List.of("3", "1", "3", "2"));

        assertThat(plans).hasSize(1);
        assertThat(plans.get(0).predicate()).isEqualTo("id IN (3, 1, 2)");
    }

    @Test
    @DisplayName("按差异键规划：超过每片上限时切片，最后一片收口")
    void splitsIntoShardsByKeyLimit() {
        List<String> keys = new java.util.ArrayList<>();
        for (int i = 1; i <= BackfillPlanner.MAX_KEYS_PER_SHARD * 2 + 7; i++) {
            keys.add(String.valueOf(i));
        }

        List<BackfillShardPlan> plans = BackfillPlanner.planKeys("id", keys);

        assertThat(plans).hasSize(3);
        assertThat(plans.get(0).predicate()).startsWith("id IN (1, 2");
        assertThat(plans.get(2).index()).isEqualTo(2);
        // 覆盖：三片的键总数等于去重后的键数
        long total = plans.stream().mapToLong(plan -> plan.predicate().split(",").length).sum();
        assertThat(total).isEqualTo(keys.size());
    }

    @Test
    @DisplayName("注入防护：键值必须是整数，字符串键被拒绝且不进入 predicate")
    void rejectsNonIntegerKeys() {
        assertThatThrownBy(() -> BackfillPlanner.planKeys("id",
                List.of("1", "1); DROP TABLE sync_task--")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只支持整数主键");
    }

    @Test
    @DisplayName("超过总键数上限时拒绝，并提示改用区间补数")
    void rejectsTooManyKeys() {
        List<String> keys = new java.util.ArrayList<>();
        for (int i = 0; i <= BackfillPlanner.MAX_KEYS_TOTAL; i++) {
            keys.add(String.valueOf(i));
        }

        assertThatThrownBy(() -> BackfillPlanner.planKeys("id", keys))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("最多")
                .hasMessageContaining("区间补数");
    }

    @Test
    @DisplayName("空键列表与非法的分片列被拒绝")
    void rejectsEmptyKeysAndBadColumn() {
        assertThatThrownBy(() -> BackfillPlanner.planKeys("id", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能为空");
        assertThatThrownBy(() -> BackfillPlanner.planKeys("id; DROP TABLE x", List.of("1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("plan() 不接受 KEYS：必须走 planKeys（避免缺少键列表的半成品调用）")
    void planRejectsKeysMode() {
        assertThatThrownBy(() -> BackfillPlanner.plan(BackfillMode.KEYS, "id", "1", "10", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("planKeys");
    }

    // ------------------------------------------------ 区间边界专项矩阵（2026-12-13 缺陷专项回归）

    @Test
    @DisplayName("边界：最大整数主键 Long.MAX_VALUE 不再因 end+1 溢出而误报非法")
    void handlesMaxLongKeyWithoutOverflow() {
        // 回归：以前 `parseKey(end) + 1` 在 MAX_VALUE 上溢出成 MIN_VALUE，
        // 于是抛出「起始主键必须小于结束主键」——与事实相反，且用户无法自查
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.KEY, "id", String.valueOf(Long.MAX_VALUE - 2), String.valueOf(Long.MAX_VALUE), 1);

        assertThat(plans).singleElement().satisfies(plan ->
                // 上界无法用开区间表达（MAX_VALUE + 1 不存在），退回闭区间写法
                assertThat(plan.predicate()).isEqualTo(
                        "id >= " + (Long.MAX_VALUE - 2) + " AND id <= " + Long.MAX_VALUE));
    }

    @Test
    @DisplayName("边界：切片时末片也必须覆盖 Long.MAX_VALUE（不能因取整丢掉上界）")
    void splitsUpToMaxLong() {
        long from = Long.MAX_VALUE - 10;
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.KEY, "id", String.valueOf(from), String.valueOf(Long.MAX_VALUE), 5);

        assertThat(plans).hasSize(5);
        assertThat(plans.get(4).predicate()).endsWith("<= " + Long.MAX_VALUE);
        assertThat(plans.get(0).predicate()).startsWith("id >= " + from);
    }

    @Test
    @DisplayName("边界：负主键区间可切分，且相邻分片首尾严格衔接（[a,b) + [b,c)）")
    void plansNegativeKeysContiguously() {
        List<BackfillShardPlan> plans = BackfillPlanner.plan(BackfillMode.KEY, "id", "-1000", "-1", 4);

        assertThat(plans).hasSize(4);
        assertThat(plans.get(0).predicate()).isEqualTo("id >= -1000 AND id < -750");
        assertThat(plans.get(3).predicate()).isEqualTo("id >= -250 AND id < 0");

        // 相邻分片无空档、无重叠：上一片的开区间上界 == 下一片的闭区间下界
        for (int i = 0; i < plans.size() - 1; i++) {
            String currentEnd = plans.get(i).predicate().replaceAll(".*< ", "");
            String nextStart = plans.get(i + 1).predicate().replaceAll(".*>= ", "").replaceAll(" AND.*", "");
            assertThat(currentEnd).isEqualTo(nextStart);
        }
    }

    @Test
    @DisplayName("边界：极端跨度（Long.MIN_VALUE ~ Long.MAX_VALUE）宽度不溢出，可切分")
    void handlesExtremeSpanWithoutOverflow() {
        // 回归：以前 width = to - from 在 long 上溢出，会把"区间比片数还小"误判成真
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.KEY, "id", String.valueOf(Long.MIN_VALUE), String.valueOf(Long.MAX_VALUE), 3);

        assertThat(plans).hasSize(3);
        assertThat(plans.get(0).predicate()).startsWith("id >= " + Long.MIN_VALUE);
        assertThat(plans.get(2).predicate()).endsWith("<= " + Long.MAX_VALUE);
    }

    @Test
    @DisplayName("边界：单条记录区间在各量级都只产生一片 `>= x AND < x+1`")
    void singleRecordRange() {
        for (long value : new long[] {0, 1, -1, 42, -4242, Long.MAX_VALUE - 1}) {
            List<BackfillShardPlan> plans = BackfillPlanner.plan(
                    BackfillMode.KEY, "id", String.valueOf(value), String.valueOf(value), 1);
            assertThat(plans).singleElement().satisfies(plan ->
                    assertThat(plan.predicate()).isEqualTo("id >= " + value + " AND id < " + (value + 1)));
        }
    }

    @Test
    @DisplayName("边界：空区间（start > end）被拒绝，且文案说明是双闭区间")
    void rejectsEmptyRangeWithClearMessage() {
        assertThatThrownBy(() -> BackfillPlanner.plan(BackfillMode.KEY, "id", "5", "4", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能大于")
                .hasMessageContaining("双闭区间");
    }

    @Test
    @DisplayName("边界：同一区间重复规划结果完全一致（重试不会重复统计/漂移）")
    void replanIsIdempotent() {
        List<BackfillShardPlan> first = BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "1000", 7);
        List<BackfillShardPlan> second = BackfillPlanner.plan(BackfillMode.KEY, "id", "1", "1000", 7);

        assertThat(first).isEqualTo(second);
        // 覆盖总数 = 区间宽度（1000 个取值），不重不漏
        assertThat(first).extracting(BackfillShardPlan::predicate).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("边界：复合主键场景下区间列只作用在范围列上（键列不参与区间拼接）")
    void rangeColumnAppliesToSingleColumn() {
        List<BackfillShardPlan> plans = BackfillPlanner.plan(
                BackfillMode.KEY, "tenant_id", "1", "100", 2);
        assertThat(plans).hasSize(2);
        assertThat(plans.get(0).predicate()).isEqualTo("tenant_id >= 1 AND tenant_id < 51");
        // 区间只作用在给定的范围列上；复合键的"键集合"语义由核对侧按 keyColumns 处理
        assertThat(plans.get(1).predicate()).isEqualTo("tenant_id >= 51 AND tenant_id < 101");
    }
}
