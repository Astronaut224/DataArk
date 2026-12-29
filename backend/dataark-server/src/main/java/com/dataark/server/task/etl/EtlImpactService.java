package com.dataark.server.task.etl;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.MysqlJdbcUrls;
import com.dataark.server.security.EncryptedSecret;
import com.dataark.server.security.SecretCipher;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * ETL 配置的「影响预览」（P5）：保存**之前**告诉用户这条规则会把目标端改成什么样。
 *
 * <p><b>为什么必须有</b>：行过滤是"当前状态型"语义（不满足条件的目标行会被删除，见 ADR-0042）。
 * 用户把 {@code qty > 0} 改成 {@code qty > 100} 时，界面上只是改了个数字，
 * 实际动作却是**删除目标端大量既有行**。保存前的数字比任何文案都更能拦住误操作。
 *
 * <p>本服务**只读**：对源库与目标库各执行 COUNT，不写任何数据、不落库、不改配置。
 * 计数语句里唯一的动态片段是 filter 的 MySQL 文本，它来自
 * {@code ExpressionCompiler}（不是用户输入的 SQL），与补数/核对同源。
 */
@Service
public class EtlImpactService {

    private static final Logger log = LoggerFactory.getLogger(EtlImpactService.class);

    /** 数据量大时 COUNT 也很贵：超过这个时间就放弃并说明"未能估算"，不要拖死界面。 */
    private static final int QUERY_TIMEOUT_SECONDS = 10;

    private final DataSourceRepository datasourceRepository;
    private final SecretCipher secretCipher;
    private final com.dataark.server.backfill.EtlBackfillRenderer renderer;
    private final EtlSqlCompiler sqlCompiler;

    public EtlImpactService(DataSourceRepository datasourceRepository,
                            SecretCipher secretCipher,
                            com.dataark.server.backfill.EtlBackfillRenderer renderer,
                            EtlSqlCompiler sqlCompiler) {
        this.datasourceRepository = datasourceRepository;
        this.secretCipher = secretCipher;
        this.renderer = renderer;
        this.sqlCompiler = sqlCompiler;
    }

    /**
     * 影响预览结果。
     *
     * @param sourceRows      源表总行数（-1 表示未能估算）
     * @param matchedRows     满足过滤条件的行数（无过滤 = sourceRows）
     * @param filteredOutRows 会被过滤掉的行数：**收紧过滤后目标端会删除这么多行**
     * @param sinkRows        目标表当前行数
     * @param estimatedDeleted 收紧后预计会被删除的目标行数（≤0 表示不会删）
     * @param risk            风险等级：NONE / WARN / DANGER
     * @param message         人话结论（前端直接展示，不要在前端再拼文案）
     * @param estimated       {@code false} 表示计数没跑成（超时/无权限），此时**所有数字都不可信**
     */
    public record ImpactView(long sourceRows, long matchedRows, long filteredOutRows, long sinkRows,
                             long estimatedDeleted, String risk, String message, boolean estimated,
                             String filterText) {
    }

    /**
     * 计算影响。
     *
     * @param taskId 任务（决定数据源与表）
     * @param table  表名（裸表名或 {@code db.table} 均可，与任务配置里的源表匹配）
     * @param etl    **草稿**配置（尚未保存）；为 null 表示"去掉 ETL"
     */
    public ImpactView preview(String taskId, String table, com.dataark.server.task.spec.EtlTableConfig etl,
                              TaskSpecDocument document) {
        TableRouteSpec route = document.routes().stream()
                .filter(item -> item.sourceTable().endsWith("." + bareTable(table)))
                .findFirst()
                .orElseThrow(() -> ApiException.badRequest("表 " + table + " 不在任务配置的同步表里"));

        DataSourceRecord source = datasourceRepository.findById(document.sourceDatasourceId())
                .orElseThrow(() -> ApiException.badRequest("源数据源不存在"));
        DataSourceRecord sink = datasourceRepository.findById(document.sinkDatasourceId())
                .orElseThrow(() -> ApiException.badRequest("目标数据源不存在"));

        String sourcePassword = decrypt(source);
        String sinkPassword = decrypt(sink);

        // 批次 S：草稿里的 SQL 原文必须重新派生为 AST 后再估算，不能拿旧派生字段冒充新 SQL 的影响
        if (etl != null && etl.sqlMode()) {
            if (sqlCompiler == null) {
                return new ImpactView(-1, -1, -1, -1, -1, "UNKNOWN",
                        "SQL 编译器未装配，未估算影响", false, null);
            }
            EtlSqlCompiler.Derivation derivation = sqlCompiler.derive(
                    document.sourceDatasourceId(), document.sinkDatasourceId(),
                    route.sourceTable(), route.sinkTable(), etl);
            if (!derivation.problems().isEmpty()) {
                return new ImpactView(-1, -1, -1, -1, -1, "UNKNOWN",
                        "SQL 草稿尚未通过编译，未估算影响：" + derivation.problems().get(0).toMessage(),
                        false, null);
            }
            etl = derivation.route().etl();
        }

        String filterText = null;
        if (etl != null && !etl.isEmpty()) {
            try {
                com.dataark.server.backfill.EtlBackfillRenderer.ComputedTexts texts =
                        renderer.renderComputedTexts(source.id(), withEtl(route, etl));
                filterText = texts == null ? null : texts.filterSql();
            } catch (RuntimeException e) {
                // 渲染不出 filter 就不能估算"会删多少行"——宁可明确说估不出来，也不给假数字
                log.info("影响预览无法渲染 filter（task={} table={}）：{}", taskId, table, e.getMessage());
                return new ImpactView(-1, -1, -1, -1, -1, "UNKNOWN",
                        "过滤条件暂时无法编译，未估算影响：" + e.getMessage(), false, null);
            }
        }

        long sourceRows = count(source, sourcePassword, route.sourceTable(), null, "源表");
        long sinkRows = count(sink, sinkPassword, route.sinkTable(), null, "目标表");
        long matchedRows = filterText == null
                ? sourceRows
                : count(source, sourcePassword, route.sourceTable(), filterText, "源表（过滤后）");

        return decide(sourceRows, matchedRows, sinkRows, filterText);
    }

    /**
     * 由三个计数推出结论（纯函数，便于单测）。
     *
     * <p>任何一个计数为负数（超时/无权限）→ 结论必须是 {@code estimated=false} + `UNKNOWN`：
     * **不能**拿"估不出来"冒充"没有影响"（A8 的同类错误）。
     */
    static ImpactView decide(long sourceRows, long matchedRows, long sinkRows, String filterText) {
        boolean estimated = sourceRows >= 0 && matchedRows >= 0 && sinkRows >= 0;
        if (!estimated) {
            return new ImpactView(Math.max(sourceRows, -1), Math.max(matchedRows, -1), -1,
                    Math.max(sinkRows, -1), -1, "UNKNOWN",
                    "未能完成计数（超时或无权限），影响未估算；这不代表没有影响", false, filterText);
        }
        long filteredOut = filterText == null ? 0 : Math.max(0, sourceRows - matchedRows);
        long estimatedDeleted = Math.max(0, sinkRows - matchedRows);
        if (estimatedDeleted > 0) {
            return new ImpactView(sourceRows, matchedRows, filteredOut, sinkRows, estimatedDeleted,
                    "DANGER", "按新规则，目标端预计会被删除 " + estimatedDeleted + " 行（目标现有 "
                    + sinkRows + " 行，满足过滤条件的只有 " + matchedRows + " 行）。"
                    + "行过滤是「当前状态型」语义：不满足条件的行会被删除，这个动作不可回滚。",
                    true, filterText);
        }
        if (filteredOut > 0) {
            return new ImpactView(sourceRows, matchedRows, filteredOut, sinkRows, estimatedDeleted,
                    "WARN", "源端有 " + filteredOut + " 行不满足过滤条件（不会同步）；"
                    + "目标端现有行数与预期一致，预计不会删除数据。", true, filterText);
        }
        return new ImpactView(sourceRows, matchedRows, filteredOut, sinkRows, estimatedDeleted,
                "NONE", "过滤条件不排除任何行，预计不会删除目标端数据。", true, filterText);
    }

    /** 只读 COUNT；失败返回 -1（调用方据此把结论降级为"未估算"）。 */
    private long count(DataSourceRecord datasource, String password, String table, String filter,
                       String label) {
        String sql = "SELECT COUNT(*) FROM " + quoteQualified(table)
                + (filter == null || filter.isBlank() ? "" : " WHERE (" + filter + ")");
        Properties properties = new Properties();
        properties.setProperty("user", datasource.username());
        properties.setProperty("password", password == null ? "" : password);
        String url = MysqlJdbcUrls.build(datasource.host(), datasource.port(), datasource.database());
        try (Connection connection = DriverManager.getConnection(url, properties);
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet rows = statement.executeQuery(sql)) {
                return rows.next() ? rows.getLong(1) : -1;
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("影响预览计数失败（{}）：{}", label, e.getMessage());
            return -1;
        }
    }

    /** 校验过的库表名：两段标识符各自加反引号，避免大小写与保留字问题。 */
    static String quoteQualified(String qualified) {
        String[] parts = qualified.split("\\.");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (!out.isEmpty()) {
                out.append('.');
            }
            out.append('`').append(part.replace("`", "``")).append('`');
        }
        return out.toString();
    }

    private static String bareTable(String table) {
        int dot = table.indexOf('.');
        return dot < 0 ? table : table.substring(dot + 1);
    }

    /** 用草稿 etl 生成一个"临时路由"，只为借用渲染器（不落库、不进任务）。 */
    private static TableRouteSpec withEtl(TableRouteSpec route, com.dataark.server.task.spec.EtlTableConfig etl) {
        return new TableRouteSpec(route.sourceTable(), route.sinkTable(), route.columns(), etl);
    }

    private String decrypt(DataSourceRecord datasource) {
        EncryptedSecret secret = datasourceRepository.findSecret(datasource.id())
                .orElseThrow(() -> ApiException.badRequest("数据源未保存密码：" + datasource.name()));
        return secretCipher.decrypt(datasource.id(), secret);
    }
}
