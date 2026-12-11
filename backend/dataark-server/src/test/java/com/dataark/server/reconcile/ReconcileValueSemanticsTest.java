package com.dataark.server.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ColumnMapping;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 核对比较语义（值层面）：DECIMAL / NULL / 字符串 / 整数与布尔 / 二进制与大文本 / 扫描截断。
 *
 * <p>口径来自 ADR-0015 §1、§3：
 * <ul>
 *   <li>只依赖「归一化文本的相等性」，不借 SQL collation（大小写、尾随空格在 Java 侧是
 *       <b>精确</b>比较，不是忽略大小写/忽略空白）；</li>
 *   <li>能按语义等价的就归一（DECIMAL 去尾随 0、时间统一文本、二进制 Base64）；</li>
 *   <li>真实漂移必须留住（{@code NULL} vs {@code ""}、大小写、空白、数值真的不同）。</li>
 * </ul>
 *
 * <p>每个用例都同时覆盖两层：{@code ValueNormalizer}（怎么归一）+ {@code ReconcileService.compare}
 * （归一后怎么判一致），因为「归一对了但比对写错」同样是假差异的来源。
 */
class ReconcileValueSemanticsTest {

    // ---------------------------------------------------------------- (a) DECIMAL 数值语义

    @Test
    @DisplayName("(a) DECIMAL 按数值语义比：5.25 与 5.250000 一致（不是按字符串比）")
    void decimalComparesByNumericValue() {
        assertThat(ValueNormalizer.normalize(new BigDecimal("5.25"))).isEqualTo("5.25");
        assertThat(ValueNormalizer.normalize(new BigDecimal("5.250000"))).isEqualTo("5.25");
        assertThat(diff(new BigDecimal("5.25"), new BigDecimal("5.250000")).fieldDiffs()).isZero();
    }

    @Test
    @DisplayName("(a) 只差 scale 的计算结果不误报：0.1+0.2 与 0.30 / 2.5000 一致")
    void decimalScaleFromArithmeticDoesNotDiff() {
        // BigDecimal 的 0.1+0.2 是 0.3（scale=1），目标端可能落成 0.30（scale=2）
        BigDecimal computed = new BigDecimal("0.1").add(new BigDecimal("0.2"));
        assertThat(computed).isEqualTo(new BigDecimal("0.3"));
        assertThat(diff(computed, new BigDecimal("0.30")).fieldDiffs()).isZero();
        // ETL-P3-DESIGN §0.1 的真实场景：同一表达式在 CDC 侧 scale-0、MySQL 侧保留 4 位
        assertThat(diff(new BigDecimal("2.5"), new BigDecimal("2.5000")).fieldDiffs()).isZero();
        assertThat(diff(new BigDecimal("2.5000"), new BigDecimal("2.5")).fieldDiffs()).isZero();
        // DECIMAL(30,10) 保留下来的 10 位小数也归一掉
        assertThat(diff(new BigDecimal("2.5000000000"), new BigDecimal("2.5")).fieldDiffs()).isZero();
    }

    @Test
    @DisplayName("(a) 数值真的不同必须报：5.25 与 5.26 是差异（归一不能吞掉真实差异）")
    void decimalRealDifferenceIsReported() {
        ReconcileService.Comparison comparison = diff(new BigDecimal("5.25"), new BigDecimal("5.26"));

        assertThat(comparison.fieldDiffs()).isEqualTo(1);
        assertThat(comparison.diffs()).singleElement().satisfies(record -> {
            assertThat(record.kind()).isEqualTo(ReconcileKind.FIELD);
            assertThat(record.columnName()).isEqualTo("name");
            assertThat(record.sourceValue()).isEqualTo("5.25");
            assertThat(record.sinkValue()).isEqualTo("5.26");
        });
    }

    // ---------------------------------------------------------------- (b) 目标字段精度

    @Test
    @DisplayName("(b) 目标列小数位更宽不误报：源 DECIMAL(12,4) 落成目标 DECIMAL(20,6)")
    void decimalTargetPrecisionIsNormalized() {
        // 源端 scale=4（5.2500），落列后 scale=6（5.250000）
        assertThat(diff(new BigDecimal("5.2500"), new BigDecimal("5.250000")).fieldDiffs()).isZero();
        // 结构侧同样不报：这是加宽，不是收窄
        assertThat(schemaCompare("amount", "decimal(12,4)", "decimal(20,6)")).isEmpty();
        // 反向（收窄）才报 WARNING —— 说明「不报」是有条件的，不是一律放过
        assertThat(schemaCompare("amount", "decimal(12,4)", "decimal(20,2)"))
                .singleElement()
                .satisfies(finding -> {
                    assertThat(finding.severity()).isEqualTo(SchemaComparator.Severity.WARNING);
                    assertThat(finding.reason()).isEqualTo(SchemaComparator.Reason.PRECISION_LOSS);
                });
    }

    // ---------------------------------------------------------------- (c) NULL

    @Test
    @DisplayName("(c) NULL 语义：两侧同为 NULL 一致；NULL vs 空串 / NULL vs \"0\" 都是真实差异")
    void nullSemantics() {
        assertThat(diff(null, null).fieldDiffs()).isZero();
        assertThat(diff(null, "").fieldDiffs()).isEqualTo(1);
        assertThat(diff("", "").fieldDiffs()).isZero();
        // 源端 NULL 被同步成 "0" 也是漂移，不能被归一成同一个值
        assertThat(diff(null, "0").fieldDiffs()).isEqualTo(1);
        // 归一化层面就必须是两个不同文本（否则行哈希会碰撞，差异被整行「一致」吞掉）
        assertThat(ValueNormalizer.normalize(null)).isNull();
        assertThat(ValueNormalizer.normalize("")).isEmpty();
        assertThat(ValueNormalizer.normalize(null)).isNotEqualTo(ValueNormalizer.normalize(""));
    }

    @Test
    @DisplayName("(c) NULL → \"\" 的差异样本能定位到列与两侧原文，可直接回查复现")
    void nullVersusEmptyIsExplainable() {
        ReconcileService.Comparison comparison = diff(null, "");

        assertThat(comparison.diffs()).singleElement().satisfies(record -> {
            assertThat(record.kind()).isEqualTo(ReconcileKind.FIELD);
            assertThat(record.columnName()).isEqualTo("name");
            assertThat(record.sourceValue()).isNull();
            assertThat(record.sinkValue()).isEmpty();
        });
    }

    // ---------------------------------------------------------------- (d) 字符串

    @Test
    @DisplayName("(d) 字符串精确比较：不 trim、不折叠大小写（沿用 ADR-0015 §1 的口径）")
    void stringComparesExactly() {
        assertThat(diff("abc", "abc").fieldDiffs()).isZero();
        // 大小写不同就是差异：UPPER() 算错时必须能被发现，不能被「忽略大小写」掩盖
        assertThat(diff("abc", "ABC").fieldDiffs()).isEqualTo(1);
        // 空白不同也是差异：不做 trim（尾随空格在 MySQL VARCHAR 里是有效内容）
        assertThat(diff("abc", "abc ").fieldDiffs()).isEqualTo(1);
        assertThat(diff(" abc", "abc").fieldDiffs()).isEqualTo(1);
        // 归一化本身不做任何文本加工
        assertThat(ValueNormalizer.normalize(" Abc ")).isEqualTo(" Abc ");
        assertThat(ValueNormalizer.normalize("ABC")).isEqualTo("ABC");
    }

    @Test
    @DisplayName("(d) UPPER() 计算列结果：与源端同一表达式结果逐字符一致才算一致")
    void computedUpperColumnMustMatchExactly() {
        // 计算列 UPPER(s1) 在两侧都算出 ABC → 一致
        assertThat(diff("ABC", "ABC").fieldDiffs()).isZero();
        // 若 CDC/补数侧算成了小写（表达式或引擎差异），必须如实报差异
        ReconcileService.Comparison comparison = diff("abc", "ABC");
        assertThat(comparison.fieldDiffs()).isEqualTo(1);
        assertThat(comparison.diffs()).singleElement().satisfies(record -> {
            assertThat(record.columnName()).isEqualTo("name");
            assertThat(record.sourceValue()).isEqualTo("abc");
            assertThat(record.sinkValue()).isEqualTo("ABC");
        });
    }

    // ---------------------------------------------------------------- (f) 整数 / 布尔 / 二进制 / 大文本

    @Test
    @DisplayName("(f) 整数与 BIGINT：Long / BigInteger / 数值字符串归一一致，UNSIGNED 上界不丢")
    void integerRepresentations() {
        assertThat(ValueNormalizer.normalize(Long.MAX_VALUE)).isEqualTo("9223372036854775807");
        assertThat(diff(Long.MAX_VALUE, new BigInteger("9223372036854775807")).fieldDiffs()).isZero();
        assertThat(ValueNormalizer.normalize(new BigInteger("18446744073709551615")))
                .isEqualTo("18446744073709551615");
        // 一侧 Long、一侧字符串 "123"（驱动差异）
        assertThat(diff(123, "123").fieldDiffs()).isZero();
    }

    @Test
    @DisplayName("(f) BOOLEAN 与整数不互相归一：true 与 1 语义不同（口径见 ValueNormalizerTest）")
    void booleanIsNotInteger() {
        assertThat(ValueNormalizer.normalize(Boolean.TRUE)).isEqualTo("true");
        assertThat(ValueNormalizer.normalize(1)).isEqualTo("1");
        assertThat(diff(Boolean.TRUE, 1).fieldDiffs()).isEqualTo(1);
        // 两侧列都是布尔语义（MySQL tinyint(1) 与 Doris boolean 都由驱动返回 Boolean）时一致
        assertThat(diff(Boolean.TRUE, Boolean.TRUE).fieldDiffs()).isZero();
        // 未验证风险（需真实 MySQL+Doris）：MysqlJdbcUrls 固定 tinyInt1isBit=false，
        // 若 MySQL 侧 tinyint(1) 读成 Integer(1)、Doris 侧 boolean 读成 Boolean(true)，
        // 这两个逻辑同值会报差异 —— 而 SchemaComparator 明确把 tinyint(1) 与 boolean 判为兼容。
        // 两侧驱动实际返回什么类型，本次没有实例可验，故只记录现象、不在此断言。
    }

    @Test
    @DisplayName("(f) 二进制与大文本不截断：同内容同 Base64，超长文本尾部一字符差异也能发现")
    void binaryAndLongTextAreNotTruncated() {
        byte[] bytes = new byte[8192];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) (index * 31);
        }

        String encoded = ValueNormalizer.normalize(bytes);
        assertThat(encoded).isEqualTo(Base64.getEncoder().encodeToString(bytes));
        // 8192 字节 → 4 * ceil(8192/3) = 10924 个 Base64 字符（没有被截断成前 N 字节）
        assertThat(encoded).hasSize(4 * ((bytes.length + 2) / 3));
        assertThat(diff(bytes, Arrays.copyOf(bytes, bytes.length)).fieldDiffs()).isZero();
        // 只差最后一个字节也必须报差异（尾部没被截掉）
        byte[] changed = Arrays.copyOf(bytes, bytes.length);
        changed[changed.length - 1] ^= 0xFF;
        assertThat(ValueNormalizer.normalize(changed)).isNotEqualTo(encoded);
        assertThat(diff(bytes, changed).fieldDiffs()).isEqualTo(1);

        // 大文本：20000 字符原样保留，尾部一字符差异也能发现
        String longText = "x".repeat(20_000);
        assertThat(ValueNormalizer.normalize(longText)).hasSize(20_000);
        assertThat(diff(longText, longText).fieldDiffs()).isZero();
        assertThat(diff(longText, longText.substring(0, 19_999)).fieldDiffs()).isEqualTo(1);
    }

    // ---------------------------------------------------------------- (f) 扫描截断不制造假差异

    @Test
    @DisplayName("(f) 扫描截断按同一键前缀比对：同前缀不产生假差异，少一行只报 1 个缺失")
    void truncatedPrefixComparisonDoesNotInventDiffs() {
        // 扫描 SQL 带「按组合键排序 + LIMIT maxKeys+1」（见 JdbcReconcileRowSourceTest），
        // 两侧截断点落在同一键前缀上，因此前缀内逐键比对是有意义的。
        List<ReconcileRowSource.ScannedRow> source = List.of(
                row("1", "a"), row("2", "b"), row("3", "c"));
        List<ReconcileRowSource.ScannedRow> sink = List.of(
                row("1", "a"), row("2", "b"), row("3", "c"));

        ReconcileService.Comparison same = ReconcileService.compare(
                source, sink, List.of("id"), List.of("id", "name"), 100);
        assertThat(same.missingKeys()).isZero();
        assertThat(same.extraKeys()).isZero();
        assertThat(same.fieldDiffs()).isZero();

        // 目标端少最后一行：只报 1 个缺失，不会因为「错位」把整段都报成差异
        ReconcileService.Comparison oneMissing = ReconcileService.compare(
                source, sink.subList(0, 2), List.of("id"), List.of("id", "name"), 100);
        assertThat(oneMissing.missingKeys()).isEqualTo(1);
        assertThat(oneMissing.extraKeys()).isZero();
        assertThat(oneMissing.fieldDiffs()).isZero();
    }

    // ---------------------------------------------------------------- (a) 浮点表示

    @Test
    @DisplayName("FLOAT 与 DOUBLE 表示同一十进制值时不误报（结构检查本就认为二者兼容）")
    void floatAndDoubleSameDecimalValueAgree() {
        // MySQL FLOAT 返回 Float、Doris DOUBLE 返回 Double：不能因 float→double 的二进制扩展报差异
        assertThat(ValueNormalizer.normalize(0.1f)).isEqualTo("0.1");
        assertThat(ValueNormalizer.normalize(0.1f)).isEqualTo(ValueNormalizer.normalize(0.1d));
        assertThat(diff(0.1f, 0.1d).fieldDiffs()).isZero();
        assertThat(diff(1.5f, 1.5d).fieldDiffs()).isZero();
        // 结构侧本来就不报（同族 FLOAT、容量不可比）→ 数据侧逐行报差异属自相矛盾的假差异
        assertThat(schemaCompare("amount", "float", "double")).isEmpty();
    }

    // ---------------------------------------------------------------- 工具

    /** 模拟一次真实核对：两侧各归一化一次，再按主键比对（键列 id + 比对列 id/name）。 */
    private static ReconcileService.Comparison diff(Object sourceValue, Object sinkValue) {
        return ReconcileService.compare(
                List.of(row("1", ValueNormalizer.normalize(sourceValue))),
                List.of(row("1", ValueNormalizer.normalize(sinkValue))),
                List.of("id"),
                List.of("id", "name"),
                100);
    }

    /** 组装一行「已归一化」的扫描结果（键列 id 在前，比对列 name 在后）。 */
    private static ReconcileRowSource.ScannedRow row(String key, String name) {
        List<String> values = new ArrayList<>(Arrays.asList(key, name));
        return JdbcReconcileRowSource.toRow(List.of(key), values);
    }

    private static List<SchemaComparator.Finding> schemaCompare(String column, String sourceType,
                                                                String sinkType) {
        return SchemaComparator.compare(
                List.of(new ColumnMapping(column, column)),
                schema("src_orders", column(column, sourceType)),
                schema("sink_orders", column(column, sinkType)));
    }

    private static ColumnInfo column(String name, String dataType) {
        return new ColumnInfo(name, dataType, true, null, null, null, 1);
    }

    private static TableSchema schema(String table, ColumnInfo... columns) {
        return new TableSchema("demo", table, "BASE TABLE", null, "OLAP",
                List.of(columns), List.of(), null, "", false);
    }
}
