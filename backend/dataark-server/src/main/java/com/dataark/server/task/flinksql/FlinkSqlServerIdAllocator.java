package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Flink SQL 任务的 MySQL CDC server-id 分配与唯一性检查。
 *
 * <p>每个任务占两个互不重叠的区间：左表 {@code base..base+4}、右表 {@code base+5..base+9}。
 * 分配空间从 15400 开始，紧跟现有 CDC 自动分配空间（5400–15394）之后，避免与现有 CDC
 * 自动分配的资源重叠；同时仍会检查 CDC/ETL/SQL 任务与其它 Flink SQL 任务**显式**占用的任意区间
 * （按数值区间判断重叠，而不是只比较字符串是否相同）。
 *
 * <p>这只是一个“尽力而为”的分配器：真正兜底的是任务表上的唯一索引。保存前调用
 * {@link #ensureAvailable(String, String, String)} 复核，冲突以 409
 * + {@code FLINK_SQL_SERVER_ID_CONFLICT} 明确拒绝并指出占用任务。
 */
@Component
public class FlinkSqlServerIdAllocator {

    /** Flink SQL 分配空间：15400 起、每任务 10 个号、900 个槽位（覆盖 15400–24399）。 */
    static final int SERVER_ID_BASE = 15_400;
    static final int SERVER_ID_STEP = 10;
    static final int SERVER_ID_SLOTS = 900;
    /** 每侧区间宽度 5 个 server-id（base..base+4、base+5..base+9）。 */
    static final int SERVER_ID_SPAN = 4;
    static final long SERVER_ID_MAX = 4_294_967_295L;
    private static final Pattern RANGE = Pattern.compile("(\\d{1,10})(?:-(\\d{1,10}))?");

    private final TaskRepository taskRepository;
    private final FlinkSqlTaskRepository flinkSqlTaskRepository;

    public FlinkSqlServerIdAllocator(TaskRepository taskRepository,
                                     FlinkSqlTaskRepository flinkSqlTaskRepository) {
        this.taskRepository = taskRepository;
        this.flinkSqlTaskRepository = flinkSqlTaskRepository;
    }

    /**
     * 分配一对互不冲突的 server-id 区间。
     *
     * @param excludeTaskId 更新当前任务时排除自身；创建时为 null
     */
    public ServerIdPair allocatePair(String excludeTaskId) {
        List<Occupied> occupied = occupied(excludeTaskId);
        for (int slot = 0; slot < SERVER_ID_SLOTS; slot++) {
            long start = SERVER_ID_BASE + (long) slot * SERVER_ID_STEP;
            ServerIdPair candidate = new ServerIdPair(
                    start + "-" + (start + SERVER_ID_SPAN),
                    (start + SERVER_ID_SPAN + 1) + "-" + (start + SERVER_ID_STEP - 1));
            if (!overlapsAny(occupied, parse(candidate.left()))
                    && !overlapsAny(occupied, parse(candidate.right()))) {
                return candidate;
            }
        }
        throw new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_SERVER_ID_CONFLICT,
                "Flink SQL server-id 区间已用尽（从 " + SERVER_ID_BASE + " 起共 "
                        + SERVER_ID_SLOTS + " 个槽位），请清理不再使用的任务后重试");
    }

    /**
     * 保存/更新前复核一对区间：格式合法、彼此不重叠、且不与其它 CDC/ETL/SQL/Flink SQL 任务重叠。
     * 任何不满足都以 409 + {@code FLINK_SQL_SERVER_ID_CONFLICT} 拒绝并指出占用任务。
     */
    public void ensureAvailable(String excludeTaskId, String left, String right) {
        Range leftRange = requireRange(left, "左表");
        Range rightRange = requireRange(right, "右表");
        if (leftRange.start() <= rightRange.end() && rightRange.start() <= leftRange.end()) {
            throw conflict("左、右表 server-id 区间重叠：" + left + " / " + right);
        }
        List<Occupied> occupied = occupied(excludeTaskId);
        check(occupied, left, leftRange);
        check(occupied, right, rightRange);
    }

    private static Range requireRange(String value, String side) {
        Range range = parse(value);
        if (range == null) {
            throw conflict(side + " server-id 区间格式不合法：" + value
                    + "（应为 数字 或 数字-数字）");
        }
        return range;
    }

    private static Range parse(String value) {
        if (value == null) {
            return null;
        }
        Matcher matcher = RANGE.matcher(value.trim());
        if (!matcher.matches()) {
            return null;
        }
        try {
            long start = Long.parseLong(matcher.group(1));
            long end = matcher.group(2) == null ? start : Long.parseLong(matcher.group(2));
            if (start <= 0 || end <= 0 || start > SERVER_ID_MAX || end > SERVER_ID_MAX
                    || start > end) {
                return null;
            }
            return new Range(start, end);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean overlapsAny(List<Occupied> occupied, Range candidate) {
        if (candidate == null) {
            return true;
        }
        return occupied.stream().anyMatch(entry -> overlaps(entry.range(), candidate));
    }

    private static boolean overlaps(Range first, Range second) {
        return first.start() <= second.end() && second.start() <= first.end();
    }

    private static void check(List<Occupied> occupied, String value, Range range) {
        for (Occupied entry : occupied) {
            if (overlaps(entry.range(), range)) {
                throw conflict("server-id 区间 " + value + " 与" + entry.owner()
                        + "的 " + entry.label() + " 冲突，请更换或清理占用任务");
            }
        }
    }

    private List<Occupied> occupied(String excludeTaskId) {
        List<Occupied> occupied = new ArrayList<>();
        for (TaskRecord task : taskRepository.findAll()) {
            if (task.id().equals(excludeTaskId)) {
                continue;
            }
            Range range = parse(task.serverId());
            if (range != null) {
                occupied.add(new Occupied(range, "CDC/ETL 任务「" + task.name() + "」("
                        + task.id() + ")", task.serverId()));
            }
        }
        for (FlinkSqlTaskRecord task : flinkSqlTaskRepository.findAll()) {
            if (task.id().equals(excludeTaskId)) {
                continue;
            }
            Range left = parse(task.leftServerId());
            if (left != null) {
                occupied.add(new Occupied(left, "Flink SQL 任务「" + task.name() + "」("
                        + task.id() + ") 左表", task.leftServerId()));
            }
            Range right = parse(task.rightServerId());
            if (right != null) {
                occupied.add(new Occupied(right, "Flink SQL 任务「" + task.name() + "」("
                        + task.id() + ") 右表", task.rightServerId()));
            }
        }
        return occupied;
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, ErrorCodes.FLINK_SQL_SERVER_ID_CONFLICT,
                message);
    }

    /** 一对 server-id 区间（左表、右表）。 */
    public record ServerIdPair(String left, String right) {
    }

    private record Range(long start, long end) {
    }

    private record Occupied(Range range, String owner, String label) {
    }
}
