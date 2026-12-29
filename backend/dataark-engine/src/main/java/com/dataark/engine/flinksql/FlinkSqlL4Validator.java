package com.dataark.engine.flinksql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Array;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 用部署环境中的 Flink 1.20.1 Planner + 连接器 factory 做离线编译（L4）。
 *
 * <p>L4 只执行 {@code CREATE TABLE} 注册与 {@code explainSql(INSERT)}，不调用
 * {@code executeSql(INSERT)}，因此不会提交作业、不会连接源库/目标库。
 *
 * <p>重要实现约束（本地实测）：Doris connector 在 {@code sink.enable-delete=true} 时，
 * 规划阶段会强制访问 FE 获取 Key 模型；离线 L4 不允许连库，因此离线渲染会把该选项
 * 临时覆盖为 {@code false}（真实预览仍为 {@code true}），并用 {@code sink.enable-2pc=false}
 * 避免 2PC 初始化时的 Key 查询。其余 DDL/INSERT 与真实 SQL 保持一致。
 */
public final class FlinkSqlL4Validator implements FlinkSqlOfflineCompiler {

    private final Path flinkHome;
    private final Path cdcHome;

    public FlinkSqlL4Validator(Path flinkHome, Path cdcHome) {
        this.flinkHome = flinkHome;
        this.cdcHome = cdcHome;
    }

    public static FlinkSqlOfflineCompiler fromEnvironment() {
        String cdc = System.getenv("DATAARK_ENGINE_FLINK_CDC_HOME");
        String flink = firstNonBlank(
                System.getenv("DATAARK_ENGINE_FLINK_HOME"),
                System.getenv("FLINK_HOME"));
        if (cdc == null || cdc.isBlank()) {
            return FlinkSqlOfflineCompiler.unavailable(
                    "未配置 DATAARK_ENGINE_FLINK_CDC_HOME，无法执行 Flink SQL L4");
        }
        if (flink == null || flink.isBlank()) {
            return FlinkSqlOfflineCompiler.unavailable(
                    "未配置 DATAARK_ENGINE_FLINK_HOME / FLINK_HOME，无法执行 Flink SQL L4");
        }
        return new FlinkSqlL4Validator(Path.of(flink), Path.of(cdc));
    }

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
    public synchronized FlinkSqlCompileResult compile(List<String> statements) {
        if (statements == null || statements.isEmpty()) {
            return FlinkSqlCompileResult.rejected("没有可编译的 SQL 语句");
        }
        FlinkSqlClasspathCache.Entry entry = FlinkSqlClasspathCache.entry(flinkHome, cdcHome);
        if (!entry.available()) {
            return FlinkSqlCompileResult.unavailable(
                    entry.unavailableReason() == null ? "Flink SQL L4 依赖不可用" : entry.unavailableReason());
        }
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        thread.setContextClassLoader(entry.loader());
        try {
            doCompile(entry.loader(), statements);
            return FlinkSqlCompileResult.passed();
        } catch (InvocationTargetException e) {
            Throwable root = rootCause(e);
            return FlinkSqlCompileResult.rejected(describe(root));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return FlinkSqlCompileResult.unavailable("Flink SQL L4 执行失败：" + describe(e));
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private void doCompile(ClassLoader classLoader, List<String> statements)
            throws ReflectiveOperationException {
        Class<?> settingsClass = Class.forName(
                "org.apache.flink.table.api.EnvironmentSettings", true, classLoader);
        Class<?> builderClass = Class.forName(
                "org.apache.flink.table.api.EnvironmentSettings$Builder", true, classLoader);
        Object builder = settingsClass.getMethod("newInstance").invoke(null);
        Object settings = builderClass.getMethod("build").invoke(builder);
        Class<?> tableEnvironmentClass = Class.forName(
                "org.apache.flink.table.api.TableEnvironment", true, classLoader);
        Object environment = tableEnvironmentClass.getMethod("create", settingsClass)
                .invoke(null, settings);
        Method executeSql = tableEnvironmentClass.getMethod("executeSql", String.class);
        // Flink 1.20 只提供 varargs 形式 explainSql(String, ExplainDetail...)；
        // 反射必须按数组参数查找，直接 getMethod(String.class) 会 NoSuchMethodException。
        Class<?> explainDetailClass = Class.forName(
                "org.apache.flink.table.api.ExplainDetail", true, classLoader);
        Object noExplainDetails = Array.newInstance(explainDetailClass, 0);
        Method explainSql = tableEnvironmentClass.getMethod(
                "explainSql", String.class, noExplainDetails.getClass());
        for (String statement : statements) {
            String sql = statement == null ? "" : statement.strip();
            if (sql.isEmpty()) {
                continue;
            }
            String upper = sql.toUpperCase(Locale.ROOT);
            if (upper.startsWith("INSERT") || upper.startsWith("SELECT")) {
                explainSql.invoke(environment, sql, noExplainDetails);
            } else {
                executeSql.invoke(environment, sql);
            }
        }
    }

    private static Throwable rootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static String describe(Throwable throwable) {
        String message = throwable == null ? null : throwable.getMessage();
        if (message == null || message.isBlank()) {
            message = throwable == null ? "未知错误" : throwable.getClass().getName();
        }
        message = message.replace('\n', ' ').replace('\r', ' ').trim();
        return message.length() > 500 ? message.substring(0, 500) + "…" : message;
    }
}
