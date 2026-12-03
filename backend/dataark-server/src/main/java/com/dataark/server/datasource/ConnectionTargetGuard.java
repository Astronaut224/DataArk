package com.dataark.server.datasource;

import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.security.SecretProperties;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * 连接目标合法性校验（SSRF 收敛点）。
 *
 * <p>控制点：
 * <ol>
 *   <li>host 只接受主机名或 IPv4 字面量，禁止协议、端口、路径、账号信息；</li>
 *   <li>禁止云元数据地址（169.254.0.0/16 等）——这是最典型的 SSRF 利用目标；</li>
 *   <li>库名限制为标识符字符，避免拼进 JDBC URL 时被注入查询参数；</li>
 *   <li>可选 {@code dataark.security.allowed-hosts} 白名单，配置后只允许清单内主机。</li>
 * </ol>
 *
 * <p>说明：本平台的目标就是连接内网数据库，因此默认不做“内网地址禁止”限制；
 * 生产部署应通过白名单与网络策略收敛范围（见 ADR-0004）。
 */
@Component
public class ConnectionTargetGuard {

    private static final Pattern HOST_PATTERN =
            Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$");
    private static final Pattern DATABASE_PATTERN = Pattern.compile("^[A-Za-z0-9_$-]{1,64}$");
    private static final List<String> CLOUD_METADATA_HOSTS =
            List.of("169.254.169.254", "metadata.google.internal", "metadata");

    private final SecretProperties secretProperties;

    public ConnectionTargetGuard(SecretProperties secretProperties) {
        this.secretProperties = secretProperties;
    }

    public void validate(DataSourceType type, String host, Integer port, Integer httpPort, String database) {
        if (host == null || host.isBlank()) {
            throw ApiException.badRequest("主机不能为空");
        }
        if (!HOST_PATTERN.matcher(host).matches()) {
            throw ApiException.badRequest("主机格式不合法：只允许主机名或 IPv4，不能包含协议、端口、路径或账号");
        }
        if (isCloudMetadataAddress(host)) {
            throw ApiException.badRequest("禁止连接云元数据地址");
        }
        if (!secretProperties.allowedHosts().isEmpty() && !isAllowedHost(host)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN, "主机不在允许列表内，请先在配置中登记该主机");
        }

        requirePort("JDBC 端口", port);
        if (type == DataSourceType.DORIS) {
            requirePort("FE HTTP 端口", httpPort);
        } else if (httpPort != null) {
            throw ApiException.badRequest("MySQL 数据源不应配置 HTTP 端口");
        }

        if (database != null && !database.isBlank() && !DATABASE_PATTERN.matcher(database).matches()) {
            throw ApiException.badRequest("库名只能包含字母、数字、下划线、$ 和 -，且不超过 64 个字符");
        }
    }

    private static void requirePort(String label, Integer port) {
        if (port == null) {
            throw ApiException.badRequest(label + "不能为空");
        }
        if (port < 1 || port > 65535) {
            throw ApiException.badRequest(label + "必须在 1-65535 之间");
        }
    }

    private static boolean isCloudMetadataAddress(String host) {
        String lower = host.toLowerCase();
        if (CLOUD_METADATA_HOSTS.contains(lower)) {
            return true;
        }
        // 169.254.0.0/16：链路本地地址，云厂商元数据服务通常落在这里
        return lower.startsWith("169.254.");
    }

    private boolean isAllowedHost(String host) {
        for (String allowed : secretProperties.allowedHosts()) {
            if (allowed != null && allowed.equalsIgnoreCase(host)) {
                return true;
            }
        }
        return false;
    }
}
