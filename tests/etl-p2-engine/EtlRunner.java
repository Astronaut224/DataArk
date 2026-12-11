import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.ValidationOptions;
import com.dataark.engine.pipeline.TransformRenderer;
import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.ComputedColumn;
import com.dataark.engine.spec.TableTransform;
import java.util.ArrayList;
import java.util.List;

/**
 * P2 真机验证的渲染侧驱动：用**平台自己的**渲染链路（{@code ExpressionCompiler} + {@code TransformRenderer}）
 * 产出 {@code transform.projection} 与 {@code filter}，交给 run.sh 拼 YAML 并跑真实 Flink CDC。
 *
 * <p>为什么必须这样：验收要求"不能只通过字符串生成及配置文件解析测试"。这里输出的两行文本
 * 就是平台 P2 会在生产 YAML 里写的内容，真机跑通才算集成完成。
 *
 * <p>输出（TAB 分隔）：{@code PROJECTION} / {@code FILTER} / {@code MYSQL} 三行。
 */
public final class EtlRunner {

    /** 源表结构（与 run.sh 建的表一致；全部 NOT NULL，可空列算术在本期被禁止）。 */
    private static final List<EtlColumn> SOURCE = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("qty", SqlType.intType()),
            EtlColumn.notNull("price", SqlType.decimal(10, 2)),
            EtlColumn.notNull("amount", SqlType.decimal(12, 4)),
            EtlColumn.notNull("rate", SqlType.decimal(12, 4)),
            EtlColumn.notNull("status", SqlType.string(16)),
            EtlColumn.notNull("s1", SqlType.string(16)));

    /** 计算列：目标列名 → 表达式文本（受限文本，仅测试用；生产走 AST JSON）。 */
    private record Computed(String sinkColumn, String expression) {
    }

    private static final List<Computed> COMPUTED = List.of(
            new Computed("c_amount", "ROUND(amount / 2, 2)"),
            new Computed("c_qty_big", "qty * qty"),
            new Computed("c_upper", "UPPER(s1)"),
            new Computed("c_case", "CASE WHEN qty > 0 THEN 'pos' WHEN qty = 0 THEN 'zero' ELSE 'neg' END"));

    /** 过滤条件：只引用源表字段（本期产品边界）。 */
    private static final String FILTER = "qty > 0";

    public static void main(String[] args) {
        ValidationOptions options = ValidationOptions.strict();
        List<ComputedColumn> computed = new ArrayList<>();
        List<String> mysqlSelect = new ArrayList<>();
        List<String> problems = new ArrayList<>();

        for (Computed testCase : COMPUTED) {
            ExpressionCompiler.CompileResult result =
                    ExpressionCompiler.compileStatic(testCase.expression(), SOURCE, options);
            if (!result.ok()) {
                problems.add(testCase.sinkColumn() + " <- " + testCase.expression() + " : " + result.issues());
                continue;
            }
            computed.add(new ComputedColumn(testCase.sinkColumn(), result.cdcText(), result.mysqlText()));
            mysqlSelect.add(result.mysqlText() + " AS " + testCase.sinkColumn());
        }

        ExpressionCompiler.CompileResult filter =
                ExpressionCompiler.compileStatic(FILTER, SOURCE, options);
        if (!filter.ok()) {
            problems.add("filter <- " + FILTER + " : " + filter.issues());
        }

        if (!problems.isEmpty()) {
            problems.forEach(problem -> System.err.println("  " + problem));
            System.exit(1);
        }

        // 用真实的 TableTransform + TransformRenderer 生成 projection / filter（与生产同一段代码）
        List<ColumnProjection> columns = List.of(
                new ColumnProjection("id", "id"),
                new ColumnProjection("qty", "qty"),
                new ColumnProjection("status", "status"));
        TableTransform transform = new TableTransform("etl.orders", columns, computed, filter.cdcText());

        System.out.println("PROJECTION\t" + TransformRenderer.projection(transform));
        System.out.println("FILTER\t" + TransformRenderer.filter(transform));
        System.out.println("MYSQL\t" + String.join(", ", mysqlSelect));
    }
}
