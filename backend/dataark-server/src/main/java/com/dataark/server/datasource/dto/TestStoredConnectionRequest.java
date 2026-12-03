package com.dataark.server.datasource.dto;

import jakarta.validation.constraints.Size;

/**
 * 用已保存的数据源发起测试。
 *
 * @param password 可选：填写则用该密码测试（不写库）；留空则解密已保存密码
 */
public record TestStoredConnectionRequest(@Size(max = 256, message = "密码长度不合法") String password) {
}
