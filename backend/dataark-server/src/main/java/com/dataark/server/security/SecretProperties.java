package com.dataark.server.security;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 安全相关配置。
 *
 * @param masterKey   数据源密码加密主密钥（Base64 编码的 32 字节）；为空表示未启用凭据加密
 * @param masterKeyId 主密钥标识，写入密文记录，便于将来轮换时识别
 * @param allowedHosts 可选的主机白名单（为空表示不限制）；用于收敛可连接范围
 */
@ConfigurationProperties(prefix = "dataark.security")
public record SecretProperties(String masterKey, String masterKeyId, List<String> allowedHosts) {

    public SecretProperties {
        if (masterKeyId == null || masterKeyId.isBlank()) {
            masterKeyId = "k1";
        }
        allowedHosts = allowedHosts == null ? List.of() : List.copyOf(allowedHosts);
    }
}
