package com.dataark.server.auth.sso;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 身份源验票后得到的「外部身份」。
 *
 * <p>只保留本项目真正需要的东西，另外把**原始 claims 带着**：将来接主体绑定（P1）或排障时
 * 不必再去抓一次响应，同时也便于审计里只记录必要字段、不整段落库。
 *
 * @param username    身份源认定的用户名（已 trim，未做大小写归一；归一由账号层负责）
 * @param landingPath claims 里建议的落地页（**不可信**，必须经 {@link ZnwsTicketVerifier#normalizeLandingPath}）
 * @param rawClaims   原始 claims，只读
 */
public record ExternalIdentity(String username, String landingPath, JsonNode rawClaims) {
}
