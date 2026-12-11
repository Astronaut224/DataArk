package com.dataark.engine.etl;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用**已部署的** Flink CDC jar 做离线编译校验（L4）。
 *
 * <p>为什么是"运行时加载 + 反射"而不是编译期依赖：
 * <ul>
 *   <li>{@code dataark-engine/pom.xml} 明确约定「Flink CDC 通过 YAML 契约对接，不引入其 Java 依赖」；</li>
 *   <li>CDC 发行包很大，且现场版本会随镜像升级；运行时按目录加载可以跟随部署版本，不把版本焊死在构建里；</li>
 *   <li>校验逻辑集中在这一个类里，将来若改为编译期依赖，只需替换本类实现。</li>
 * </ul>
 *
 * <p>调用约定（P0 实测得出，见 ETL-PLAN §5.3 R1）：
 * <ol>
 *   <li>{@code TransformParser.generateProjectionColumns(...)} 完成 Calcite 解析、列校验与 Janino 脚本重写；</li>
 *   <li>{@code TransformExpressionCompiler.compileExpression(key, [])} 做真正的 Janino 编译；</li>
 *   <li>{@code key} 的参数名固定为 {@code $0..$n} 且**末尾必须带 __time_zone__ / __epoch_time__**，
 *       少一个就会报 {@code Unknown variable or type "$0"}。</li>
 * </ol>
 *
 * <p>线程安全：解析/编译过程受 CDC 内部缓存影响，这里用 {@code synchronized} 串行化，
 * 校验不是热路径，串行换确定性值得。
 */
public final class CdcClasspathL4Validator implements L4Validator {

    private static final String TIME_ZONE_ARG = "__time_zone__";
    private static final String EPOCH_TIME_ARG = "__epoch_time__";

    private final Path cdcHome;
    private final Path flinkHome;
    /** 快速路径缓存；真正的复用由 {@link CdcClassLoaderCache} 保证（同进程同目录只有一个 loader）。 */
    private volatile ClassLoader loader;
    private volatile String unavailableReason;

    /**
     * @param cdcHome   CDC 发行目录（含 {@code lib/*.jar}），例如 {@code /opt/flink-cdc}
     * @param flinkHome Flink 目录（含 {@code lib/*.jar}，提供 Flink 运行时类型）
     */
    public CdcClasspathL4Validator(Path cdcHome, Path flinkHome) {
        this.cdcHome = cdcHome;
        this.flinkHome = flinkHome;
    }

    /**
     * 按环境变量构造；没配就是"不可用"，而不是报错挡住启动。
     *
     * <p>Flink 目录有两个来源，**优先平台自己的配置**：
     * <ol>
     *   <li>{@code DATAARK_ENGINE_FLINK_HOME}——平台其余部分（提交作业、CDC CLI）用的就是它；</li>
     *   <li>{@code FLINK_HOME}——Flink 官方脚本约定的变量，容器里常常只有它。</li>
     * </ol>
     *
     * <p>只认 {@code FLINK_HOME} 会踩到一个很难诊断的坑（2026-12-11 真机实测）：
     * 平台配了 {@code DATAARK_ENGINE_FLINK_HOME}、L4 却拿不到 Flink 运行时类，
     * 校验结果不是"未配置 Flink 目录"，而是 {@code NoClassDefFoundError:
     * org/apache/flink/api/common/io/ParseException}——看起来像 CDC 版本不兼容，
     * 实际只是少读了一个环境变量。
     */
    public static L4Validator fromEnvironment() {
        String cdc = System.getenv("DATAARK_ENGINE_FLINK_CDC_HOME");
        String flink = firstNonBlank(
                System.getenv("DATAARK_ENGINE_FLINK_HOME"),
                System.getenv("FLINK_HOME"));
        if (cdc == null || cdc.isBlank()) {
            return L4Validator.unavailable();
        }
        Path cdcPath = Path.of(cdc);
        Path flinkPath = flink == null || flink.isBlank() ? null : Path.of(flink);
        return new CdcClasspathL4Validator(cdcPath, flinkPath);
    }

    /** 环境变量回退顺序：平台自己的配置优先，其次才是 Flink 官方约定的 FLINK_HOME。 */
    static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }

    @Override
    public synchronized L4Result validateProjection(List<ProjectionItem> projection, List<EtlColumn> sourceColumns) {
        ClassLoader classLoader = loader();
        if (classLoader == null) {
            return L4Result.unavailable(unavailableReason == null ? "CDC 依赖不可用" : unavailableReason);
        }
        // Janino 生成的类是**用线程上下文类加载器**去解析符号的（实测：不设置就会报
        // Could not load "org.apache.flink.cdc.runtime.functions.impl.AiFunctions"）。
        // 校验结束必须还原，避免污染调用方线程。
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(classLoader);
        try {
            return doValidate(classLoader, projection, sourceColumns);
        } catch (InvocationTargetException e) {
            Throwable root = rootCause(e);
            return L4Result.rejected(describe(root));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return L4Result.unavailable("L4 校验执行失败：" + describe(e));
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @SuppressWarnings("unchecked")
    private L4Result doValidate(ClassLoader classLoader, List<ProjectionItem> projection,
                                List<EtlColumn> sourceColumns) throws ReflectiveOperationException {
        Class<?> dataTypes = Class.forName("org.apache.flink.cdc.common.types.DataTypes", true, classLoader);
        Class<?> dataType = Class.forName("org.apache.flink.cdc.common.types.DataType", true, classLoader);
        Class<?> columnClass = Class.forName("org.apache.flink.cdc.common.schema.Column", true, classLoader);
        Class<?> metadataColumn = Class.forName(
                "org.apache.flink.cdc.common.source.SupportedMetadataColumn", true, classLoader);
        Class<?> parser = Class.forName("org.apache.flink.cdc.runtime.parser.TransformParser", true, classLoader);

        // 1) 源表结构 → CDC Column 列表
        Map<String, EtlColumn> byName = new LinkedHashMap<>();
        List<Object> columns = new ArrayList<>();
        Method physicalColumn = columnClass.getMethod("physicalColumn", String.class, dataType);
        for (EtlColumn etlColumn : sourceColumns) {
            byName.put(etlColumn.name(), etlColumn);
            columns.add(physicalColumn.invoke(null, etlColumn.name(), toCdcType(dataTypes, etlColumn.type())));
        }

        // 输出列类型由调用方（ExpressionCompiler）给出：CDC 编译时要用它做返回类型，
        // 用"第一个原始列"去猜会直接编译失败（实测：Assignment conversion not possible）
        Map<String, SqlType> outputTypes = new LinkedHashMap<>();
        for (ProjectionItem item : projection) {
            outputTypes.put(item.outputName(), item.outputType());
        }

        // 2) 拼 projection 文本：`表达式 AS 列名`
        StringBuilder text = new StringBuilder();
        for (ProjectionItem item : projection) {
            if (!text.isEmpty()) {
                text.append(", ");
            }
            text.append(item.cdcText()).append(" AS ").append(item.outputName());
        }

        Object emptyMetadata = java.lang.reflect.Array.newInstance(metadataColumn, 0);
        Method generate = parser.getMethod("generateProjectionColumns",
                String.class, List.class, List.class, emptyMetadata.getClass());
        List<Object> projectionColumns = (List<Object>) generate.invoke(
                null, text.toString(), columns, new ArrayList<>(), emptyMetadata);

        // 3) 逐项编译（直通列没有脚本表达式，跳过）
        Class<?> projectionColumnClass = Class.forName(
                "org.apache.flink.cdc.runtime.operators.transform.ProjectionColumn", true, classLoader);
        Class<?> keyClass = Class.forName(
                "org.apache.flink.cdc.runtime.operators.transform.TransformExpressionKey", true, classLoader);
        Class<?> compilerClass = Class.forName(
                "org.apache.flink.cdc.runtime.operators.transform.TransformExpressionCompiler", true, classLoader);
        Method getScript = projectionColumnClass.getMethod("getScriptExpression");
        Method getExpression = projectionColumnClass.getMethod("getExpression");
        Method getOriginalColumns = projectionColumnClass.getMethod("getOriginalColumnNames");
        Method getNameMap = projectionColumnClass.getMethod("getColumnNameMap");
        Method getColumn = projectionColumnClass.getMethod("getColumn");
        Method getName = columnClass.getMethod("getName");
        Method of = keyClass.getMethod("of", String.class, String.class, List.class, List.class,
                Class.class, Map.class);
        Method compile = compilerClass.getMethod("compileExpression", keyClass, List.class);

        for (Object projectionColumn : projectionColumns) {
            String script = (String) getScript.invoke(projectionColumn);
            List<String> originalColumns = (List<String>) getOriginalColumns.invoke(projectionColumn);
            if (script == null || originalColumns == null || originalColumns.isEmpty()) {
                continue; // 直通列
            }
            Map<String, String> nameMap = (Map<String, String>) getNameMap.invoke(projectionColumn);
            String expression = (String) getExpression.invoke(projectionColumn);
            Object outputColumn = getColumn.invoke(projectionColumn);
            String outputName = (String) getName.invoke(outputColumn);

            List<String> argumentNames = new ArrayList<>();
            List<Class<?>> argumentClasses = new ArrayList<>();
            for (int i = 0; i < originalColumns.size(); i++) {
                EtlColumn source = byName.get(originalColumns.get(i));
                if (source == null) {
                    return L4Result.rejected("投影引用了未知列：" + originalColumns.get(i));
                }
                argumentNames.add("$" + i);
                argumentClasses.add(javaClassOf(source.type()));
            }
            argumentNames.add(TIME_ZONE_ARG);
            argumentClasses.add(String.class);
            argumentNames.add(EPOCH_TIME_ARG);
            argumentClasses.add(Long.class);

            SqlType outputType = outputTypes.get(outputName);
            if (outputType == null) {
                outputType = byName.containsKey(outputName)
                        ? byName.get(outputName).type()
                        : fallbackType(byName, originalColumns);
            }
            Object key = of.invoke(null, expression, script, argumentNames, argumentClasses,
                    javaClassOf(outputType), nameMap);
            compile.invoke(null, key, new ArrayList<>());
        }
        return L4Result.passed();
    }

    /** 输出列类型未知时的兜底：按 JDK 类型反推一个可用的 SqlType（只影响编译参数，不影响生产）。 */
    private static SqlType fallbackType(Map<String, EtlColumn> byName, List<String> originalColumns) {
        for (String name : originalColumns) {
            EtlColumn column = byName.get(name);
            if (column != null) {
                return column.type();
            }
        }
        return SqlType.string(255);
    }

    private Object toCdcType(Class<?> dataTypes, SqlType type) throws ReflectiveOperationException {
        return switch (type.kind()) {
            case INT -> dataTypes.getMethod("INT").invoke(null);
            case BIGINT -> dataTypes.getMethod("BIGINT").invoke(null);
            case DECIMAL -> dataTypes.getMethod("DECIMAL", int.class, int.class)
                    .invoke(null, type.precision(), type.scale());
            case STRING -> dataTypes.getMethod("STRING").invoke(null);
            case BOOLEAN -> dataTypes.getMethod("BOOLEAN").invoke(null);
        };
    }

    private static Class<?> javaClassOf(SqlType type) {
        return switch (type.kind()) {
            case INT -> Integer.class;
            case BIGINT -> Long.class;
            case DECIMAL -> java.math.BigDecimal.class;
            case STRING -> String.class;
            case BOOLEAN -> Boolean.class;
        };
    }

    private static Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static String describe(Throwable throwable) {
        String message = throwable.getMessage();
        if (message == null || message.isBlank()) {
            message = throwable.getClass().getName();
        }
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }

    /**
     * 取类加载器（同进程同目录共享一个）。
     *
     * <p>**不能在这里 new URLClassLoader**：实测每新建一个会泄漏约 19 MB Metaspace / 3100 个类，
     * 且 GC 回收不掉（见 {@link CdcClassLoaderCache} 的类注释）。
     */
    private ClassLoader loader() {
        ClassLoader current = loader;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (loader != null) {
                return loader;
            }
            CdcClassLoaderCache.Entry entry = CdcClassLoaderCache.entry(cdcHome, flinkHome);
            if (!entry.available()) {
                unavailableReason = entry.unavailableReason();
                return null;
            }
            loader = entry.loader();
            return loader;
        }
    }

}
