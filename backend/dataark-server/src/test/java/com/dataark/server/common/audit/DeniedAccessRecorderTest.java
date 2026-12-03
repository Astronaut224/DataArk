package com.dataark.server.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 越权拒绝聚合器的边界行为（B42）。
 *
 * <p>这些场景在接口层很难构造（要让窗口过期、要把键打满），但都在生产里会发生，
 * 所以单独用单元测试钉住：
 * <ol>
 *   <li>键达到上限后**不再新增键**，也不能抛异常（并发写失败会让 403 变成 500）；</li>
 *   <li>窗口滚动时把旧窗口的最终次数写回，再为下一个窗口落新记录；</li>
 *   <li>审计写库失败不能影响调用方（被拒绝的请求已经返回 403，不能因为记录失败而炸）。</li>
 * </ol>
 */
class DeniedAccessRecorderTest {

    private AuditLogRepository repository() {
        AuditLogRepository repository = mock(AuditLogRepository.class);
        when(repository.insertReturningId(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        return repository;
    }

    @Test
    @DisplayName("同一键在同一窗口内只写一次库，次数累计后回写")
    void aggregatesWithinWindow() {
        AuditLogRepository repository = repository();
        DeniedAccessRecorder recorder = new DeniedAccessRecorder(repository, 60, 100, true);

        for (int i = 0; i < 50; i++) {
            recorder.record("alice", "POST", "/api/v1/tasks", "FORBIDDEN");
        }
        // 只有首条 INSERT
        verify(repository, times(1)).insertReturningId(eq("alice"), eq(DeniedAccessRecorder.ACTION),
                eq("endpoint"), eq("POST /api/v1/tasks"), eq("FAILED"), anyString());

        recorder.flushNow();
        // 回写一次带累计次数的 detail
        verify(repository, times(1)).updateDetail(eq(1L),
                org.mockito.ArgumentMatchers.contains("count=50"));

        // 重复 flush 不应重复 UPDATE（计数没变）
        clearInvocations(repository);
        recorder.flushNow();
        verify(repository, never()).updateDetail(anyLong(), anyString());
    }

    @Test
    @DisplayName("键达到上限后丢弃新键，不抛异常、不再写库（有界）")
    void boundedKeys() {
        AuditLogRepository repository = repository();
        DeniedAccessRecorder recorder = new DeniedAccessRecorder(repository, 60, 3, true);

        // 打满 3 个键
        recorder.record("alice", "GET", "/api/v1/a", "FORBIDDEN");
        recorder.record("alice", "GET", "/api/v1/b", "FORBIDDEN");
        recorder.record("alice", "GET", "/api/v1/c", "FORBIDDEN");
        assertThat(recorder.trackedKeys()).isEqualTo(3);

        // 第 4 个键被丢弃：不新增跟踪、不写库、不抛异常
        clearInvocations(repository);
        recorder.record("alice", "GET", "/api/v1/d", "FORBIDDEN");
        assertThat(recorder.trackedKeys()).isEqualTo(3);
        verify(repository, never()).insertReturningId(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("窗口滚动：回写旧窗口次数，并为新窗口落一条新记录")
    void rollsOverWindow() throws Exception {
        AuditLogRepository repository = repository();
        // 窗口 1 秒：用真实时间等过一个窗口，避免依赖可注入时钟带来的复杂度
        DeniedAccessRecorder recorder = new DeniedAccessRecorder(repository, 1, 100, true);

        recorder.record("bob", "POST", "/api/v1/tasks", "FORBIDDEN");
        recorder.record("bob", "POST", "/api/v1/tasks", "FORBIDDEN");
        verify(repository, times(1)).insertReturningId(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());

        Thread.sleep(1_200);

        // 新窗口的第一次：应先回写旧窗口 count=2，再 INSERT 新记录
        recorder.record("bob", "POST", "/api/v1/tasks", "FORBIDDEN");
        verify(repository, times(1)).updateDetail(eq(1L),
                org.mockito.ArgumentMatchers.contains("count=2"));
        verify(repository, times(2)).insertReturningId(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("审计写库失败不影响调用方（响应已经发出，不能因为记录失败而炸）")
    void writeFailureDoesNotThrow() {
        AuditLogRepository repository = mock(AuditLogRepository.class);
        when(repository.insertReturningId(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenThrow(new IllegalStateException("库锁住了"));
        DeniedAccessRecorder recorder = new DeniedAccessRecorder(repository, 60, 100, true);

        // 不抛异常即通过
        recorder.record("carol", "DELETE", "/api/v1/datasources/ds_1", "FORBIDDEN");
        recorder.flushNow();
    }

    @Test
    @DisplayName("关闭开关或没有身份时不记录")
    void disabledOrAnonymous() {
        AuditLogRepository repository = repository();
        DeniedAccessRecorder disabled = new DeniedAccessRecorder(repository, 60, 100, false);
        disabled.record("alice", "POST", "/api/v1/tasks", "FORBIDDEN");

        DeniedAccessRecorder enabled = new DeniedAccessRecorder(repository, 60, 100, true);
        enabled.record(null, "POST", "/api/v1/tasks", "FORBIDDEN");
        enabled.record("  ", "POST", "/api/v1/tasks", "FORBIDDEN");

        verify(repository, never()).insertReturningId(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }
}
