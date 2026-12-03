package com.dataark.migrator;

/**
 * 迁移解析失败：**必须是可读的、能告诉用户「文件哪里不对」**的错误。
 *
 * <p>与引擎侧的异常一样，这里不吞细节：上传者需要知道是「不是 KTR」「太大」「有外部实体」
 * 还是「压缩包里有路径穿越」。
 */
public class KettleException extends RuntimeException {

    private final String code;

    public KettleException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static KettleException unsupported(String message) {
        return new KettleException("UNSUPPORTED_FILE", message);
    }

    public static KettleException insecure(String message) {
        return new KettleException("INSECURE_INPUT", message);
    }

    public static KettleException malformed(String message) {
        return new KettleException("MALFORMED_XML", message);
    }

    public static KettleException tooLarge(String message) {
        return new KettleException("TOO_LARGE", message);
    }
}
