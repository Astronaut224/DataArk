package com.dataark.server.feature;

import java.util.Arrays;
import java.util.Optional;

/**
 * 可运行时开关的平台功能清单（运维中心 → 功能开关）。
 *
 * <p>新增功能开关时在枚举里加一项，并：
 * <ol>
 *   <li>在 {@link FeatureSwitchService#defaultEnabled(FeatureKey)} 里给出配置文件默认值；</li>
 *   <li>在真正的能力闸门里调用 {@link FeatureSwitchService#enabled(FeatureKey)}；</li>
 *   <li>同步更新 docs/API.md 与 OpenAPI 契约。</li>
 * </ol>
 *
 * <p>名称与说明是界面文案的唯一真源，前端不维护第二套。
 */
public enum FeatureKey {

    FLINK_SQL(
            "flink-sql",
            "Flink SQL 流式任务",
            "开启后，同步任务页显示「Flink SQL 流式」页签，可新建、编辑、查看版本并运行"
                    + " mysql-cdc → Flink SQL → Doris 任务。",
            "关闭时入口隐藏，/api/v1/flink-sql/** 返回 403；已运行的作业不会被自动终止。"
                    + "配置文件 dataark.flink-sql.enabled 只作为默认值。"),

    ETL(
            "etl",
            "ETL 数据转换（CDC 任务）",
            "开启后，CDC 任务的编辑表单开放 ETL 配置与校验，/api/v1/etl/** 可用；"
                    + "关闭时相关接口返回 403，新建或修改带 ETL 配置的任务会被拒绝。",
            "dataark.etl.enabled 只作为默认值；关闭不会自动终止已运行作业，"
                    + "也不会删除已保存的任务、版本或运行记录。");

    private final String key;
    private final String name;
    private final String description;
    private final String effectHint;

    FeatureKey(String key, String name, String description, String effectHint) {
        this.key = key;
        this.name = name;
        this.description = description;
        this.effectHint = effectHint;
    }

    public String key() {
        return key;
    }

    public String displayName() {
        return name;
    }

    public String description() {
        return description;
    }

    public String effectHint() {
        return effectHint;
    }

    public static Optional<FeatureKey> fromKey(String key) {
        if (key == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(feature -> feature.key.equals(key))
                .findFirst();
    }
}
