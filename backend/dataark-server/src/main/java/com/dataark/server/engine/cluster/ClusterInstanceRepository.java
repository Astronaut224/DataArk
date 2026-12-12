package com.dataark.server.engine.cluster;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * 专属集群实例台账的读写（V037）。
 *
 * <p>只做存储，不做判定：状态机、准入与回收都在 {@link DedicatedClusterService}，
 * 免得"什么算占用容量"这类规则被 SQL 条件重新定义一遍（两边不一致时最难查）。
 */
@Repository
public class ClusterInstanceRepository {

    private static final RowMapper<ClusterInstance> MAPPER = (rs, rowNum) -> new ClusterInstance(
            rs.getString("id"),
            rs.getString("task_id"),
            rs.getInt("task_version"),
            rs.getString("run_id"),
            ClusterStatus.valueOf(rs.getString("status")),
            rs.getString("rest_url"),
            rs.getInt("rest_port"),
            rs.getInt("rpc_port"),
            rs.getLong("jm_pid"),
            rs.getLong("tm_pid"),
            rs.getString("state_dir"),
            rs.getInt("jm_memory_mb"),
            rs.getInt("tm_memory_mb"),
            rs.getInt("slots"),
            rs.getString("last_error"),
            Instant.parse(rs.getString("created_at")),
            Instant.parse(rs.getString("updated_at")));

    private final JdbcTemplate jdbcTemplate;

    public ClusterInstanceRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(ClusterInstance instance) {
        jdbcTemplate.update("""
                INSERT INTO engine_cluster_instance
                    (id, task_id, task_version, run_id, status, rest_url, rest_port, rpc_port,
                     jm_pid, tm_pid, state_dir, jm_memory_mb, tm_memory_mb, slots, last_error,
                     created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                instance.id(), instance.taskId(), instance.taskVersion(), instance.runId(),
                instance.status().name(), instance.restUrl(), instance.restPort(),
                instance.rpcPort(), instance.jmPid(), instance.tmPid(), instance.stateDir(),
                instance.jmMemoryMb(), instance.tmMemoryMb(), instance.slots(),
                instance.lastError(), instance.createdAt().toString(),
                instance.updatedAt().toString());
    }

    public void update(ClusterInstance instance) {
        jdbcTemplate.update("""
                UPDATE engine_cluster_instance
                   SET status = ?, run_id = ?, jm_pid = ?, tm_pid = ?, last_error = ?, updated_at = ?
                 WHERE id = ?
                """,
                instance.status().name(), instance.runId(), instance.jmPid(), instance.tmPid(),
                instance.lastError(), instance.updatedAt().toString(), instance.id());
    }

    public Optional<ClusterInstance> findById(String id) {
        return jdbcTemplate.query("SELECT * FROM engine_cluster_instance WHERE id = ?", MAPPER, id)
                .stream().findFirst();
    }

    public Optional<ClusterInstance> findActiveByTask(String taskId) {
        return jdbcTemplate.query("""
                        SELECT * FROM engine_cluster_instance
                         WHERE task_id = ? AND status IN ('PROVISIONING','RUNNING','STOPPING')
                         ORDER BY created_at DESC LIMIT 1
                        """, MAPPER, taskId)
                .stream().findFirst();
    }

    /** 按运行找集群：刷新状态、停止、取消都必须打到**作业所在的那个集群**上。 */
    public Optional<ClusterInstance> findActiveByRun(String runId) {
        return jdbcTemplate.query("""
                        SELECT * FROM engine_cluster_instance
                         WHERE run_id = ? AND status IN ('PROVISIONING','RUNNING','STOPPING')
                         ORDER BY created_at DESC LIMIT 1
                        """, MAPPER, runId)
                .stream().findFirst();
    }

    public List<ClusterInstance> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM engine_cluster_instance WHERE task_id = ? ORDER BY created_at DESC",
                MAPPER, taskId);
    }

    public List<ClusterInstance> findAll() {
        return jdbcTemplate.query(
                "SELECT * FROM engine_cluster_instance ORDER BY created_at DESC", MAPPER);
    }

    /** 当前仍占资源的实例（准入计数用）。 */
    public List<ClusterInstance> findConsuming() {
        return jdbcTemplate.query("""
                SELECT * FROM engine_cluster_instance
                 WHERE status IN ('PROVISIONING','RUNNING','STOPPING')
                 ORDER BY created_at
                """, MAPPER);
    }

    /** 平台启动时用来找"上次没收拾干净"的实例。 */
    public List<ClusterInstance> findUnfinished() {
        return jdbcTemplate.query("""
                SELECT * FROM engine_cluster_instance
                 WHERE status IN ('PROVISIONING','RUNNING','STOPPING','FAILED')
                 ORDER BY created_at
                """, MAPPER);
    }

    public List<ClusterInstance> findByStatus(ClusterStatus status) {
        return jdbcTemplate.query("SELECT * FROM engine_cluster_instance WHERE status = ?",
                MAPPER, status.name());
    }

    /** 端口是否已被某个实例占着（端口号持久化，重启后仍要避开）。 */
    public boolean portTaken(int restPort, int rpcPort) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM engine_cluster_instance
                 WHERE status <> 'DESTROYED' AND (rest_port = ? OR rpc_port = ?)
                """, Integer.class, restPort, rpcPort);
        return count != null && count > 0;
    }
}
