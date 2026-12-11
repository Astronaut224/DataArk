import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.ValidationOptions;
import java.util.ArrayList;
import java.util.List;

/**
 * P1 真实引擎验证的渲染侧驱动：用**平台自己的** {@link ExpressionCompiler} 把一组表达式
 * 渲染成 CDC 投影与 MySQL 选择列，供 run.sh 拼进 pipeline YAML 并与 MySQL 对照。
 *
 * <p>为什么要这么绕：验收要求"不能仅以单元测试通过代替真实引擎验证"，
 * 而真实引擎吃的是渲染出来的**文本**。所以必须让平台渲染器产出文本、再让它去跑，
 * 才能证明"平台渲染的写法在真实 CDC 上可执行且与 MySQL 一致"。
 *
 * <p>输出（两行，TAB 分隔）：
 * <pre>
 * CDC&#9;id, ROUND(d1 / d2, 2) AS c_div, ...
 * MYSQL&#9;`id`, ROUND((`d1` / `d2`), 2) AS c_div, ...
 * </pre>
 *
 * <p>退出码非 0 时打印每个表达式的问题码——**任何一个白名单表达式渲染失败都算验证失败**。
 */
public final class RenderRunner {

    /** 源表结构（与 run.sh 里建的表一致，全部 NOT NULL：可空列算术已被白名单禁止）。 */
    private static final List<EtlColumn> SOURCE = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("i1", SqlType.intType()),
            EtlColumn.notNull("i2", SqlType.intType()),
            EtlColumn.notNull("d1", SqlType.decimal(12, 4)),
            EtlColumn.notNull("d2", SqlType.decimal(12, 4)),
            EtlColumn.notNull("s1", SqlType.string(16)));

    /** 目标列名 + 表达式 + 是否直通（直通列不带 AS）。 */
    private record Case(String outputColumn, String expression, boolean passthrough) {
    }

    private static final List<Case> CASES = List.of(
            new Case("id", "id", true),
            new Case("c_add", "i1 + i2", false),
            new Case("c_mul", "i1 * i2", false),
            new Case("c_cast", "CAST(i1 AS DECIMAL(20,4))", false),
            new Case("c_dadd", "d1 + d2", false),
            new Case("c_dmul", "d1 * d2", false),
            new Case("c_round", "ROUND(d1, 1)", false),
            new Case("c_div", "ROUND(d1 / d2, 2)", false),
            new Case("c_upper", "UPPER(s1)", false),
            new Case("c_case", "CASE WHEN i1 > 0 THEN 'pos' WHEN i1 = 0 THEN 'zero' ELSE 'neg' END", false));

    public static void main(String[] args) {
        // 除数是列 → 需要业务显式确认"除数可能为 0"的风险（run.sh 的数据保证 d2 非 0）
        ValidationOptions options = ValidationOptions.strict().withAllowNonLiteralDivisor(true);
        List<String> cdc = new ArrayList<>();
        List<String> mysql = new ArrayList<>();
        List<String> problems = new ArrayList<>();

        for (Case testCase : CASES) {
            if (testCase.passthrough()) {
                cdc.add(testCase.expression());
                mysql.add("`" + testCase.expression() + "`");
                continue;
            }
            ExpressionCompiler.CompileResult result =
                    ExpressionCompiler.compileStatic(testCase.expression(), SOURCE, options);
            if (!result.ok()) {
                problems.add(testCase.outputColumn() + " <- " + testCase.expression() + " : "
                        + result.issues());
                continue;
            }
            cdc.add(result.cdcText() + " AS " + testCase.outputColumn());
            mysql.add(result.mysqlText() + " AS " + testCase.outputColumn());
        }

        if (!problems.isEmpty()) {
            System.err.println("以下表达式未通过平台校验，无法用于真实引擎验证：");
            problems.forEach(problem -> System.err.println("  " + problem));
            System.exit(1);
        }
        System.out.println("CDC\t" + String.join(", ", cdc));
        System.out.println("MYSQL\t" + String.join(", ", mysql));
    }
}
