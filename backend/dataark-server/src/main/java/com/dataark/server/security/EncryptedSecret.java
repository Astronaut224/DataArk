package com.dataark.server.security;

/**
 * 数据源密码密文。
 *
 * @param ciphertext Base64 编码的 AES-GCM 密文（含 128 位认证标签）
 * @param nonce      Base64 编码的 12 字节随机 nonce
 * @param keyId      加密时使用的主密钥标识
 */
public record EncryptedSecret(String ciphertext, String nonce, String keyId) {
}
