package com.dataark.server.task.dto;

/**
 * 提交/恢复请求体。
 *
 * @param savepointPath 可选；给出时 CLI 会以 {@code -s} 从该保存点恢复（RESUME）
 */
public record SubmitRequest(String savepointPath) {
}
