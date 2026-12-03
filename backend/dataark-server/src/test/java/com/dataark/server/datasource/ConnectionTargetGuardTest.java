package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.security.SecretProperties;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ConnectionTargetGuardTest {

    private static ConnectionTargetGuard guard(List<String> allowedHosts) {
        return new ConnectionTargetGuard(new SecretProperties("", "k1", allowedHosts));
    }

    @Test
    @DisplayName("合法的 MySQL 目标通过校验")
    void acceptsValidMysqlTarget() {
        guard(List.of()).validate(DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo_db");

        guard(List.of()).validate(DataSourceType.MYSQL, "mysql.internal", 3306, null, null);
    }

    @Test
    @DisplayName("拒绝带协议/端口/路径的主机，防止拼出任意 URL")
    void rejectsHostWithSchemeOrPath() {
        ConnectionTargetGuard guard = guard(List.of());

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "http://127.0.0.1", 3306, null, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("主机格式不合法");
        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1:3306", 3306, null, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1/x", 3306, null, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("拒绝云元数据地址（典型 SSRF 目标）")
    void rejectsCloudMetadataHost() {
        ConnectionTargetGuard guard = guard(List.of());

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "169.254.169.254", 3306, null, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("云元数据");
        assertThatThrownBy(() -> guard.validate(DataSourceType.DORIS, "169.254.10.10", 9030, 8030, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("端口越界与缺失被拒绝")
    void rejectsInvalidPorts() {
        ConnectionTargetGuard guard = guard(List.of());

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", null, null, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("JDBC 端口不能为空");
        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", 0, null, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", 70000, null, null))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("MySQL 不允许 HTTP 端口；Doris 必须提供（由服务层补默认值）")
    void enforcesTypeSpecificPorts() {
        ConnectionTargetGuard guard = guard(List.of());

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", 3306, 8030, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("MySQL 数据源不应配置 HTTP 端口");
        assertThatThrownBy(() -> guard.validate(DataSourceType.DORIS, "127.0.0.1", 9030, null, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("FE HTTP 端口不能为空");
    }

    @Test
    @DisplayName("库名只允许标识符字符，阻止注入 URL 查询参数")
    void rejectsUnsafeDatabaseName() {
        ConnectionTargetGuard guard = guard(List.of());

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo?x=1"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("库名");
        guard.validate(DataSourceType.MYSQL, "127.0.0.1", 3306, null, "demo_db-1$");
    }

    @Test
    @DisplayName("配置白名单后，只允许清单内主机")
    void enforcesAllowedHosts() {
        ConnectionTargetGuard guard = guard(List.of("mysql.internal", "doris.internal"));

        guard.validate(DataSourceType.MYSQL, "mysql.internal", 3306, null, null);

        assertThatThrownBy(() -> guard.validate(DataSourceType.MYSQL, "127.0.0.1", 3306, null, null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("允许列表");
    }
}
