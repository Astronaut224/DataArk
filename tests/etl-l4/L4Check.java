import com.dataark.engine.etl.CdcClasspathL4Validator;
import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.ValidationOptions;
import java.nio.file.Path;
import java.util.List;

/**
 * 验证 L4 适配器在**真实 CDC 发行包**上的行为（P1 验收：L4 编译期校验与保护）。
 *
 * <p>两组断言：
 * <ol>
 *   <li><b>适配器直连</b>：手工给"渲染文本 + 输出类型"，验证它能编译正确写法、
 *       拒绝坑 1 写法（DECIMAL*INT / 字面量 double）与未知列；</li>
 *   <li><b>端到端</b>：走 {@link ExpressionCompiler}（解析→类型校验→双渲染→L4），
 *       验证平台自己产出的写法在真实 CDC 上确实可编译。</li>
 * </ol>
 * 任何一条不符合预期就非 0 退出：**"L4 不可用"绝不能被当成通过**。
 */
public final class L4Check {

    private static final List<EtlColumn> SOURCE = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("price", SqlType.decimal(10, 2)),
            EtlColumn.notNull("qty", SqlType.intType()),
            EtlColumn.notNull("amount", SqlType.decimal(12, 4)),
            EtlColumn.notNull("d1", SqlType.decimal(12, 4)),
            EtlColumn.notNull("d2", SqlType.decimal(12, 4)),
            EtlColumn.notNull("status", SqlType.string(16)));

    public static void main(String[] args) {
        Path cdcHome = Path.of(args.length > 0 ? args[0] : "/opt/flink-cdc");
        Path flinkHome = Path.of(args.length > 1 ? args[1] : "/opt/flink");
        L4Validator validator = new CdcClasspathL4Validator(cdcHome, flinkHome);
        int failures = 0;

        System.out.println("== A) 适配器直连（手工文本 + 明确输出类型）");
        // 平台允许的写法：应通过。注意字面量要 CAST 成与列同型（这正是 TypeChecker 会做的事）
        failures += direct("正确：ROUND(amount / CAST(2 AS DECIMAL(12,4)), 2)", validator, true,
                "ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)", "c_div", SqlType.decimal(12, 2));
        failures += direct("正确：整数提升后的乘法", validator, true,
                "(CAST(qty AS BIGINT) * CAST(qty AS BIGINT))", "c_mul", SqlType.bigint());
        // 坑 1：DECIMAL * INT（不 CAST）
        failures += direct("坑1：ROUND(price * qty, 2)", validator, false,
                "ROUND((price * qty), 2)", "c_bad1", SqlType.decimal(20, 2));
        // 坑 1 变体：字面量小数被编成 double
        failures += direct("坑1变体：price * 1.06", validator, false,
                "ROUND((price * 1.06), 2)", "c_bad2", SqlType.decimal(20, 2));
        // 未知列：Calcite 阶段就该拒
        failures += direct("未知列：UPPER(no_such_col)", validator, false,
                "UPPER(no_such_col)", "c_bad3", SqlType.string(16));

        System.out.println();
        System.out.println("== B) 端到端（平台自己渲染的写法必须可编译）");
        ValidationOptions options = ValidationOptions.strict().withAllowNonLiteralDivisor(true);
        failures += compile("ROUND(amount / 2, 2)", options, validator);
        failures += compile("qty * qty", options, validator);
        failures += compile("CAST(qty AS DECIMAL(20,4))", options, validator);
        failures += compile("UPPER(status)", options, validator);
        failures += compile("CASE WHEN qty > 0 THEN 'pos' ELSE 'neg' END", options, validator);
        failures += compile("ROUND(d1 / d2, 2)", options, validator);

        System.out.println();
        if (failures == 0) {
            System.out.println("L4 结论：适配器在真实 CDC 发行包上可加载、可编译、可拒绝；"
                    + "平台渲染的写法全部通过真实编译。");
            System.exit(0);
        }
        System.out.println("L4 有 " + failures + " 项不符合预期");
        System.exit(1);
    }

    private static int direct(String tag, L4Validator validator, boolean shouldCompile,
                              String cdcText, String outputName, SqlType outputType) {
        L4Result result = validator.validateProjection(
                List.of(new L4Validator.ProjectionItem(cdcText, outputName, outputType)), SOURCE);
        boolean ok = result.available() && result.compiled() == shouldCompile;
        System.out.printf("[%s] %-46s available=%s compiled=%s %s%n",
                ok ? "PASS" : "FAIL", tag, result.available(), result.compiled(),
                result.detail().isEmpty() ? "" : ":: " + result.detail());
        return ok ? 0 : 1;
    }

    private static int compile(String expression, ValidationOptions options, L4Validator validator) {
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compile(expression, SOURCE, options, validator);
        boolean ok = result.ok() && result.l4Verified();
        System.out.printf("[%s] %-46s cdc=%s %s%n",
                ok ? "PASS" : "FAIL", expression,
                result.cdcText(), ok ? "" : ":: " + result.issues());
        return ok ? 0 : 1;
    }
}
