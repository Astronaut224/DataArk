package com.dataark.server.datasource.probe;

/**
 * 单条权限的预检结论。
 *
 * @param privilege 权限名（大写，如 {@code REPLICATION CLIENT}）
 * @param state     判定结论；{@code UNKNOWN} 表示没读到授权信息，不能当成通过
 * @param required  当前配置下是否必需（开启「快照不加锁」后 RELOAD 变为非必需）
 * @param purpose   这个权限用来干什么，写给 DBA 看
 * @param evidence  判定依据（授权文本 / 实测结果），冲突时以实测为准
 */
public record PrivilegeCheck(
        String privilege,
        GrantState state,
        boolean required,
        String purpose,
        String evidence) {

    public enum GrantState {
        GRANTED,
        MISSING,
        UNKNOWN
    }

    public boolean isProblem() {
        return required && state != GrantState.GRANTED;
    }
}
