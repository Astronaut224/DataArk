package com.dataark.server.datasource.probe;

/**
 * JDBC URL 构造。集中在这里的原因是：URL 只能由服务端根据已校验的字段拼装，
 * 不允许用户直接提交 JDBC URL 或任意连接属性（防止 SSRF 与属性注入）。
 *
 * <p>安全相关参数说明：
 * <ul>
 *   <li>{@code allowLoadLocalInfile=false}、{@code allowUrlInLocalInfile=false}：禁止 LOCAL INFILE 读文件；</li>
 *   <li>{@code autoDeserialize=false}：禁止反序列化攻击面；</li>
 *   <li>{@code allowPublicKeyRetrieval}：由配置控制（默认开启以兼容非 TLS 的 caching_sha2_password）。</li>
 * </ul>
 * 账号密码不进入 URL，只通过 {@link java.util.Properties} 传递。
 */
public final class JdbcUrls {

    private JdbcUrls() {
    }

    public static String build(String host, int port, String database, ProbeProperties properties) {
        String normalizedDatabase = (database == null) ? "" : database;
        return "jdbc:mysql://" + host + ":" + port + "/" + normalizedDatabase
                + "?connectTimeout=" + properties.connectTimeoutMs()
                + "&socketTimeout=" + properties.readTimeoutMs()
                + "&allowLoadLocalInfile=false"
                + "&allowUrlInLocalInfile=false"
                + "&autoDeserialize=false"
                + "&allowPublicKeyRetrieval=" + properties.allowPublicKeyRetrieval();
    }
}
