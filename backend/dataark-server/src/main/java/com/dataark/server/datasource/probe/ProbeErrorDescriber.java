package com.dataark.server.datasource.probe;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;

/**
 * 把探测异常转换成可读、可脱敏的失败原因。
 *
 * <p>原则：只使用异常类型、SQLState 与 vendor error code 做映射，**不回传原始 message**，
 * 避免把主机、账号、连接串等内容带进 API 响应或前端页面。
 */
public final class ProbeErrorDescriber {

    public static final int MYSQL_ACCESS_DENIED = 1045;
    public static final int MYSQL_HOST_NOT_ALLOWED = 1130;
    public static final int MYSQL_UNKNOWN_DATABASE = 1049;

    private ProbeErrorDescriber() {
    }

    public static String describe(Throwable error) {
        if (error instanceof UnknownHostException) {
            return "主机名无法解析";
        }
        if (error instanceof SocketTimeoutException) {
            return "连接超时";
        }
        if (error instanceof ConnectException) {
            return "端口不可达或被拒绝";
        }
        if (error instanceof SQLException sqlException) {
            return describeSql(sqlException);
        }
        if (error instanceof IOException) {
            return "网络错误（" + error.getClass().getSimpleName() + "）";
        }
        return "探测失败（" + error.getClass().getSimpleName() + "）";
    }

    private static String describeSql(SQLException error) {
        String state = error.getSQLState();
        int vendorCode = error.getErrorCode();
        if (vendorCode == MYSQL_ACCESS_DENIED || "28000".equals(state)) {
            return "认证失败：用户名或密码错误（code=" + vendorCode + "）";
        }
        if (vendorCode == MYSQL_HOST_NOT_ALLOWED) {
            return "主机未被数据库允许连接（code=" + vendorCode + "）";
        }
        if (vendorCode == MYSQL_UNKNOWN_DATABASE) {
            return "库不存在或无权访问（code=" + vendorCode + "）";
        }
        if ("42000".equals(state)) {
            return "权限不足或语句被拒绝（SQLState=42000）";
        }
        if ("08S01".equals(state) || "08001".equals(state)) {
            return "无法建立数据库连接（SQLState=" + state + "）";
        }
        return "数据库返回错误（SQLState=" + (state == null ? "无" : state) + "，vendorCode=" + vendorCode + "）";
    }
}
