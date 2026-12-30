package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.UncategorizedSQLException;

class FlinkSqlTargetClaimServiceTest {

    @Test
    void mapsSqliteUniqueConstraintToTargetConflict() {
        FlinkSqlTargetClaimRepository claimRepository = mock(FlinkSqlTargetClaimRepository.class);
        FlinkSqlTaskRepository taskRepository = mock(FlinkSqlTaskRepository.class);
        FlinkSqlRunRepository runRepository = mock(FlinkSqlRunRepository.class);
        FlinkSqlTargetIdentity target = new FlinkSqlTargetIdentity("sink", "demo.order_wide");
        FlinkSqlTargetClaim owner = new FlinkSqlTargetClaim(target, "task_owner", 1);
        when(claimRepository.findByTask("task_new")).thenReturn(List.of());
        when(claimRepository.findByTarget(target))
                .thenReturn(Optional.empty(), Optional.of(owner));
        SQLException sqlite = new SQLException(
                "[SQLITE_CONSTRAINT_PRIMARYKEY] A PRIMARY KEY constraint failed "
                        + "(UNIQUE constraint failed: flink_sql_target_claim.sink_datasource_id, "
                        + "flink_sql_target_claim.target_table)",
                "SQLITE_CONSTRAINT_PRIMARYKEY", 19);
        doThrow(new UncategorizedSQLException("insert claim", "INSERT ...", sqlite))
                .when(claimRepository).insert(target, "task_new", 1);
        Instant now = Instant.now();
        when(taskRepository.findById("task_owner")).thenReturn(Optional.of(
                new FlinkSqlTaskRecord("task_owner", "拥有者任务", null, "src", "sink", 1,
                        "15400-15404", "15405-15409", "tester", now, now)));

        FlinkSqlTargetClaimService service = new FlinkSqlTargetClaimService(
                claimRepository, taskRepository, runRepository, new ObjectMapper());

        assertThatThrownBy(() -> service.reconcileForTask("task_new", Map.of(target, 1)))
                .isInstanceOf(ApiException.class)
                .satisfies(error -> {
                    ApiException api = (ApiException) error;
                    assertThat(api.code()).isEqualTo(ErrorCodes.FLINK_SQL_TARGET_CONFLICT);
                    assertThat(api.getMessage()).contains("拥有者任务")
                            .contains("task_owner").contains("v1");
                });
    }
}
