import com.dataark.engine.etl.CdcClasspathL4Validator;
import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.ValidationOptions;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.etl.SqlType;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.nio.file.Path;
import java.util.List;

/**
 * 类加载器生命周期探针（P1 遗留问题排查）。
 *
 * <p>回答两个问题：
 * <ol>
 *   <li>**每次校验都新建** {@link CdcClasspathL4Validator} 时，类加载器与 Metaspace 是否持续增长？</li>
 *   <li>复用**同一个** validator 时是否稳定？</li>
 * </ol>
 *
 * <p>只做编译校验，不提交任何 Flink 作业，因此不会污染 JM/TM。
 *
 * <p>用法：{@code java -cp engine.jar:L4ProbeDir LoaderProbe /opt/flink-cdc /opt/flink 25}
 */
public final class LoaderProbe {

    private static final List<EtlColumn> SOURCE = List.of(
            EtlColumn.notNull("amount", SqlType.decimal(12, 4)),
            EtlColumn.notNull("qty", SqlType.intType()));

    public static void main(String[] args) {
        Path cdcHome = Path.of(args.length > 0 ? args[0] : "/opt/flink-cdc");
        Path flinkHome = Path.of(args.length > 1 ? args[1] : "/opt/flink");
        int iterations = args.length > 2 ? Integer.parseInt(args[2]) : 25;

        System.out.println("== 基线 ==");
        snapshot("baseline");

        System.out.printf("%n== A) 每轮新建 validator（%d 轮）==%n", iterations);
        for (int i = 1; i <= iterations; i++) {
            L4Validator validator = new CdcClasspathL4Validator(cdcHome, flinkHome);
            boolean ok = compileWith(validator);
            if (!ok) {
                System.out.println("  第 " + i + " 轮编译未通过（探针本身有问题，先停下）");
                return;
            }
            if (i % 5 == 0) {
                snapshot("A/" + i);
            }
        }

        System.out.printf("%n== B) 复用同一个 validator（%d 轮）==%n", iterations);
        L4Validator shared = new CdcClasspathL4Validator(cdcHome, flinkHome);
        for (int i = 1; i <= iterations; i++) {
            compileWith(shared);
            if (i % 5 == 0) {
                snapshot("B/" + i);
            }
        }

        System.out.println();
        System.out.println("判读：A 的 loadedClasses 与 metaspace 若持续上升 => 新建 validator 会累积类加载器；"
                + "B 持平 => 复用即可控。");
    }

    /**
     * 用**平台渲染器**产出待编译文本，再交给 L4。
     *
     * <p>不能手写 {@code ROUND((amount / 2), 2)}：字面量 2 必须被 CAST 成 DECIMAL(12,4)，
     * 否则 CDC 报 {@code divides(BigDecimal, int)} 无匹配——这正是 P1 真机抓到的坑。
     */
    private static boolean compileWith(L4Validator validator) {
        ExpressionCompiler.CompileResult result = ExpressionCompiler.compile(
                "ROUND(amount / 2, 2)", SOURCE, ValidationOptions.strict(), validator);
        if (!result.ok()) {
            System.out.println("    平台校验未通过：" + result.issues());
            return false;
        }
        return result.l4Verified();
    }

    private static void snapshot(String tag) {
        long metaspaceUsed = -1;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if ("Metaspace".equals(pool.getName())) {
                metaspaceUsed = pool.getUsage().getUsed();
            }
        }
        long loaded = ManagementFactory.getClassLoadingMXBean().getTotalLoadedClassCount();
        long unloaded = ManagementFactory.getClassLoadingMXBean().getUnloadedClassCount();
        System.out.printf("  %-10s metaspaceUsed=%6.1f MB  loadedClasses=%-7d unloadedClasses=%-7d liveClasses=%d%n",
                tag, metaspaceUsed / 1024.0 / 1024.0, loaded, unloaded, loaded - unloaded);
        System.gc();
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
