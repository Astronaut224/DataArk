package com.dataark.server.common.audit;

import com.dataark.server.common.audit.dto.AuditLogView;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 操作审计（写入 B41、查询 B11）。
 *
 * <p>操作者取 {@link ActorContext#current()}：请求线程上是真实登录用户名，
 * 后台线程上是 {@code system}。detail 中禁止写入密码、密文、完整连接串。
 *
 * <p>{@code result} 只允许 {@code SUCCESS} / {@code FAILED} 两个取值 ——
 * 「登录失败」这类记录如果也写 SUCCESS，审计表就在撒谎。
 *
 * <p>时间统一用 {@link AuditTimestamps} 的固定宽度形式写入：查询侧据此用字符串比较
 * 做范围过滤与排序，字典序与时间序一致（详见该类注释）。
 */
@Repository
public class AuditLogRepository {

    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    private static final String COLUMNS =
            "id, actor, action, object_type, object_id, result, detail, created_at";

    private static final RowMapper<AuditLogView> ROW_MAPPER = (rs, rowNum) -> new AuditLogView(
            rs.getLong("id"),
            rs.getString("actor"),
            rs.getString("action"),
            rs.getString("object_type"),
            rs.getString("object_id"),
            rs.getString("result"),
            rs.getString("detail"),
            rs.getString("created_at"));

    private final JdbcTemplate jdbcTemplate;

    public AuditLogRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 记录一次成功的操作。 */
    public void record(String action, String objectType, String objectId, String detail) {
        insert(action, objectType, objectId, SUCCESS, detail);
    }

    /** 记录一次被拒绝/失败的操作（如登录失败、原密码错误）。 */
    public void recordFailure(String action, String objectType, String objectId, String detail) {
        insert(action, objectType, objectId, FAILED, detail);
    }

    /**
     * 插入一条记录并返回新行 id（B42：拒绝事件需要后续回写累计次数）。
     *
     * <p>为什么不用 {@code SELECT last_insert_rowid()}：它是**连接级**状态，
     * JdbcTemplate 从池里取到哪条连接不确定，另起一次查询可能拿到别的连接的值。
     * 这里让驱动直接返回生成的键。
     */
    public long insertReturningId(String actor, String action, String objectType, String objectId,
                                  String result, String detail) {
        org.springframework.jdbc.support.GeneratedKeyHolder keyHolder =
                new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            java.sql.PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO sync_audit_log (actor, action, object_type, object_id, result, detail, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, actor);
            statement.setString(2, action);
            statement.setString(3, objectType);
            statement.setString(4, objectId);
            statement.setString(5, result);
            statement.setString(6, detail);
            statement.setString(7, AuditTimestamps.now());
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? 0L : key.longValue();
    }

    /** 更新某条审计的 detail（B42：把聚合窗口内的累计次数写回）。 */
    public void updateDetail(long id, String detail) {
        jdbcTemplate.update("UPDATE sync_audit_log SET detail = ? WHERE id = ?", detail, id);
    }

    private void insert(String action, String objectType, String objectId, String result, String detail) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_audit_log (actor, action, object_type, object_id, result, detail, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                ActorContext.current(),
                action,
                objectType,
                objectId,
                result,
                detail,
                AuditTimestamps.now());
    }

    // ------------------------------------------------------------------ 查询（B11）

    /**
     * 按条件分页查询，按时间倒序（同一时刻用自增 id 兜底，保证翻页稳定）。
     *
     * <p>用 {@code LIMIT/OFFSET} 而不是游标：审计页需要「跳页」与总数，
     * 数据量是管理平台量级（万级），深翻页代价可接受。
     */
    public List<AuditLogView> search(AuditLogFilter filter) {
        List<Object> params = new ArrayList<>();
        String where = whereClause(filter, params);
        params.add(filter.size());
        params.add(filter.offset());
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM sync_audit_log" + where
                        + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                ROW_MAPPER,
                params.toArray());
    }

    /** 满足条件的总条数（与分页无关）。 */
    public long count(AuditLogFilter filter) {
        List<Object> params = new ArrayList<>();
        String where = whereClause(filter, params);
        Long total = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_audit_log" + where, Long.class, params.toArray());
        return total == null ? 0L : total;
    }

    /**
     * 某次运行**最后一次发起停止/取消**的时间；没有记录则返回 {@code null}。
     *
     * <p>用途：判断 STOPPING 卡了多久，好做超时兜底。
     * 不能用 {@code run.startedAt}（作业可能已经跑了很久，正常停止会被误判超时），
     * 也不能用 {@code updatedAt}（保存点解析每轮都会刷新它，超时永远不成立 —— 实测卡死 1 小时）。
     * 停止请求本身会写一条 {@code TASK_STOP}/{@code TASK_CANCEL} 审计，那才是准确起点。
     */
    public java.time.Instant lastStopRequestedAt(String runId) {
        List<String> rows = jdbcTemplate.query(
                "SELECT created_at FROM sync_audit_log "
                        + "WHERE object_type = 'task_run' AND object_id = ? "
                        + "AND action IN ('TASK_STOP', 'TASK_CANCEL') "
                        + "ORDER BY created_at DESC, id DESC LIMIT 1",
                (rs, n) -> rs.getString(1),
                runId);
        if (rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(rows.get(0).trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 实际出现过的动作，供前端筛选下拉（按动作名排序）。 */
    public List<String> distinctActions() {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT action FROM sync_audit_log ORDER BY action", String.class);
    }

    /** 构造 WHERE，并把绑定参数按顺序填进 {@code params}。 */
    private static String whereClause(AuditLogFilter filter, List<Object> params) {
        List<String> conditions = new ArrayList<>();
        addEquals(conditions, params, "actor", filter.actor());
        addEquals(conditions, params, "action", filter.action());
        addEquals(conditions, params, "object_type", filter.objectType());
        addEquals(conditions, params, "object_id", filter.objectId());
        addEquals(conditions, params, "result", filter.result());

        if (filter.from() != null) {
            conditions.add("created_at >= ?");
            params.add(filter.from());
        }
        if (filter.to() != null) {
            conditions.add("created_at <= ?");
            params.add(filter.to());
        }
        if (filter.keyword() != null) {
            // 转义 LIKE 通配符，避免用户输入的 % / _ 变成通配
            conditions.add("detail LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(filter.keyword()) + "%");
        }
        return conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
    }

    private static void addEquals(List<String> conditions, List<Object> params, String column, String value) {
        if (value != null) {
            conditions.add(column + " = ?");
            params.add(value);
        }
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
