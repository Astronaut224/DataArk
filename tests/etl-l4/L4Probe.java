import java.lang.reflect.*;
import java.math.BigDecimal;
import java.util.*;

/**
 * ETL 表达式「L4 校验」可行性探针（P0 / R1）。
 *
 * <p>目的：证明**不提交 Flink 作业**也能判定一条投影表达式能否被 Flink CDC 编译执行，
 * 从而把「提交成功、运行期崩」的类型错误挡在提交前（见 docs/ETL-PLAN.md §6.6 与 §5.3 R1）。
 *
 * <p>做法：复用 Flink CDC 自身的两个公开入口——
 * <ol>
 *   <li>{@code TransformParser.generateProjectionColumns(...)}：Calcite 解析 + 列校验 + 重写成 Janino 脚本；</li>
 *   <li>{@code TransformExpressionCompiler.compileExpression(key, [])}：Janino 真正编译。</li>
 * </ol>
 *
 * <p>为什么用反射：探针要能在**任意**装有 CDC jar 的容器里跑，不依赖编译期 classpath。
 * 平台侧落地时应改为编译期依赖（P1）。
 *
 * <p>退出码：0 = 全部符合预期；1 = 有场景与预期不符。
 */
public class L4Probe {

    static int failures = 0;

    static Object dataTypes(String spec) throws Exception {
        Class<?> d = Class.forName("org.apache.flink.cdc.common.types.DataTypes");
        if (spec.startsWith("DECIMAL(")) {
            String[] p = spec.substring("DECIMAL(".length(), spec.length() - 1).split(",");
            return d.getMethod("DECIMAL", int.class, int.class)
                    .invoke(null, Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()));
        }
        return d.getMethod(spec).invoke(null);
    }

    static Object column(String name, Object type) throws Exception {
        return Class.forName("org.apache.flink.cdc.common.schema.Column")
                .getMethod("physicalColumn", String.class,
                        Class.forName("org.apache.flink.cdc.common.types.DataType"))
                .invoke(null, name, type);
    }

    static Class<?> javaClassOf(Object dataType) {
        String n = String.valueOf(dataType).toUpperCase();
        if (n.startsWith("DECIMAL")) return BigDecimal.class;
        if (n.startsWith("BIGINT")) return Long.class;
        if (n.startsWith("INT")) return Integer.class;
        if (n.startsWith("DOUBLE")) return Double.class;
        if (n.startsWith("BOOLEAN")) return Boolean.class;
        return String.class;
    }

    @SuppressWarnings("unchecked")
    static void check(String tag, String projection, List<Object> columns, boolean expectCompile) {
        String detail = "";
        boolean compiled = false;
        try {
            Class<?> parser = Class.forName("org.apache.flink.cdc.runtime.parser.TransformParser");
            Class<?> mdCls = Class.forName("org.apache.flink.cdc.common.source.SupportedMetadataColumn");
            Object emptyMd = Array.newInstance(mdCls, 0);
            List<Object> pcs = (List<Object>) parser.getMethod("generateProjectionColumns",
                            String.class, List.class, List.class, emptyMd.getClass())
                    .invoke(null, projection, columns, new ArrayList<>(), emptyMd);

            Class<?> pcCls = Class.forName("org.apache.flink.cdc.runtime.operators.transform.ProjectionColumn");
            Class<?> keyCls = Class.forName("org.apache.flink.cdc.runtime.operators.transform.TransformExpressionKey");
            Class<?> compCls = Class.forName("org.apache.flink.cdc.runtime.operators.transform.TransformExpressionCompiler");
            Method of = keyCls.getMethod("of", String.class, String.class, List.class, List.class,
                    Class.class, Map.class);
            Method compile = compCls.getMethod("compileExpression", keyCls, List.class);
            Class<?> colCls = Class.forName("org.apache.flink.cdc.common.schema.Column");

            Map<String, Object> types = new LinkedHashMap<>();
            for (Object c : columns) {
                types.put((String) colCls.getMethod("getName").invoke(c),
                        colCls.getMethod("getType").invoke(c));
            }

            boolean any = false;
            for (Object pc : pcs) {
                String script = (String) pcCls.getMethod("getScriptExpression").invoke(pc);
                List<String> orig = (List<String>) pcCls.getMethod("getOriginalColumnNames").invoke(pc);
                if (script == null || orig == null || orig.isEmpty()) continue; // 直通列不编译
                any = true;
                Map<String, String> nameMap = (Map<String, String>) pcCls.getMethod("getColumnNameMap").invoke(pc);
                Object outCol = pcCls.getMethod("getColumn").invoke(pc);

                // CDC 的真实约定：方法参数名就是 $0..$n，末尾固定两个 __time_zone__ / __epoch_time__
                List<String> names = new ArrayList<>();
                List<Class<?>> classes = new ArrayList<>();
                for (int i = 0; i < orig.size(); i++) {
                    names.add("$" + i);
                    classes.add(javaClassOf(types.get(orig.get(i))));
                }
                names.add("__time_zone__");
                classes.add(String.class);
                names.add("__epoch_time__");
                classes.add(Long.class);

                Object key = of.invoke(null, pcCls.getMethod("getExpression").invoke(pc), script,
                        names, classes, javaClassOf(colCls.getMethod("getType").invoke(outCol)), nameMap);
                compile.invoke(null, key, new ArrayList<>());
            }
            compiled = any;
        } catch (InvocationTargetException e) {
            Throwable deepest = e.getTargetException();
            String janino = null;
            for (Throwable c = e.getTargetException(); c != null; c = c.getCause()) {
                deepest = c;
                if (c.getClass().getName().contains("CompileException")) janino = c.getMessage();
            }
            detail = (janino != null ? janino : String.valueOf(deepest.getMessage())).replace('\n', ' ');
            if (detail.length() > 200) detail = detail.substring(0, 200);
        } catch (Throwable t) {
            detail = String.valueOf(t);
        }
        boolean ok = (compiled == expectCompile);
        if (!ok) failures++;
        System.out.printf("[%s] 期望%s，实际%s  %s%n",
                ok ? "PASS" : "FAIL",
                expectCompile ? "可编译" : "被拒",
                compiled ? "可编译" : "被拒",
                detail.isEmpty() ? tag : tag + "  ::  " + detail);
    }

    public static void main(String[] args) throws Exception {
        List<Object> cols = new ArrayList<>();
        cols.add(column("id", dataTypes("BIGINT")));
        cols.add(column("order_no", dataTypes("STRING")));
        cols.add(column("price", dataTypes("DECIMAL(10,2)")));
        cols.add(column("qty", dataTypes("INT")));
        cols.add(column("status", dataTypes("STRING")));

        System.out.println("== 应被拒（坑 1 的两种真实崩溃写法 / 未知列）");
        check("DECIMAL*INT", "id, ROUND(price * qty, 2) AS amount", cols, false);
        check("DECIMAL*double 字面量", "id, ROUND(price * CAST(qty AS DECIMAL(10,0)) * 1.06, 2) AS amount", cols, false);
        check("未知列", "id, UPPER(no_such_col) AS code", cols, false);

        System.out.println("== 应通过（实测能在真实集群跑通的写法）");
        check("全 BigDecimal", "id, ROUND(price * CAST(qty AS DECIMAL(10,0)), 2) AS amount", cols, true);
        check("UPPER + CASE", "id, UPPER(order_no) AS code, CASE WHEN status = 'PAID' THEN 'paid' ELSE 'other' END AS grp", cols, true);
        check("列改名", "id, order_no AS order_code", cols, true);

        System.out.println();
        if (failures == 0) {
            System.out.println("结论：离线 L4 校验可行——上述错误在提交前即可判定，无需提交作业。");
            System.exit(0);
        }
        System.out.println("结论：有 " + failures + " 个场景与预期不符，L4 方案需重新评估。");
        System.exit(1);
    }
}
