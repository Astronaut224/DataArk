package com.dataark.engine.etl;

import java.util.Objects;

/**
 * 表达式可引用的一列：源列（用于推断）或目标列（用于容量校验）。
 *
 * @param name     列名
 * @param type     类型
 * @param nullable 是否允许 NULL——**这个标记直接决定表达式能否通过校验**：
 *                 CDC 的算术函数不做 NULL 传播（实测 {@code NULL + 2} 抛 NPE 打死作业），
 *                 所以可空列参与算术默认被拒绝。
 */
public record EtlColumn(String name, SqlType type, boolean nullable) {

    public EtlColumn {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        if (name.isBlank()) {
            throw new IllegalArgumentException("列名不能为空");
        }
    }

    public static EtlColumn of(String name, SqlType type) {
        return new EtlColumn(name, type, true);
    }

    public static EtlColumn notNull(String name, SqlType type) {
        return new EtlColumn(name, type, false);
    }
}
