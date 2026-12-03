package com.dataark.engine.spec;

import java.util.List;

/**
 * TaskSpec 校验失败：一次性返回全部问题，避免用户「改一个报一个」。
 */
public class TaskSpecException extends RuntimeException {

    private final List<String> problems;

    public TaskSpecException(List<String> problems) {
        super("TaskSpec 校验失败：" + String.join("；", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
