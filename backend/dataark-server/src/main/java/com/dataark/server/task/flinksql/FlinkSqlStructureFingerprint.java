package com.dataark.server.task.flinksql;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.IndexInfo;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.TaskRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 源/目标表结构指纹：用于保存版本时锁定"这份 SQL 是基于什么结构验证通过的"。
 *
 * <p>只包含校验与执行语义相关的结构信息（列、类型、可空性、键角色、主键/唯一键、Doris Key 模型），
 * 故意<b>不包含</b>注释、DDL 文本、默认值等展示性信息——注释调整不应被误报为结构漂移。
 * 索引按名称排序、列按位置排序，保证同构表的指纹稳定。
 */
public final class FlinkSqlStructureFingerprint {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FlinkSqlStructureFingerprint() {
    }

    public static String source(TableSchema schema, String fallbackDatabase) {
        return checksum(canonical(schema, fallbackDatabase, false));
    }

    public static String target(TableSchema schema, String fallbackDatabase) {
        return checksum(canonical(schema, fallbackDatabase, true));
    }

    private static Map<String, Object> canonical(TableSchema schema, String fallbackDatabase,
                                                 boolean target) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("database", firstNonBlank(schema.database(), fallbackDatabase));
        root.put("table", schema.table());
        root.put("truncated", schema.truncated());

        List<ColumnInfo> columns = schema.columns() == null ? List.of() : schema.columns();
        List<Map<String, Object>> columnViews = new ArrayList<>();
        columns.stream()
                .sorted(Comparator.comparingInt(ColumnInfo::position).thenComparing(ColumnInfo::name))
                .forEach(column -> {
                    Map<String, Object> view = new LinkedHashMap<>();
                    view.put("name", column.name());
                    view.put("dataType", column.dataType());
                    view.put("nullable", column.nullable());
                    view.put("columnKey", column.columnKey());
                    columnViews.add(view);
                });
        root.put("columns", columnViews);

        if (target) {
            DorisKeyModel keyModel = schema.keyModel();
            Map<String, Object> key = new LinkedHashMap<>();
            key.put("type", keyModel == null ? null : keyModel.type());
            key.put("keyColumns", keyModel == null || keyModel.keyColumns() == null
                    ? List.of() : keyModel.keyColumns());
            root.put("keyModel", key);
        } else {
            List<Map<String, Object>> indexViews = new ArrayList<>();
            List<IndexInfo> indexes = schema.indexes() == null ? List.of() : schema.indexes();
            indexes.stream()
                    .sorted(Comparator.comparing(IndexInfo::name))
                    .forEach(index -> {
                        Map<String, Object> view = new LinkedHashMap<>();
                        view.put("name", index.name());
                        view.put("unique", index.unique());
                        view.put("columns", index.columns() == null ? List.of() : index.columns());
                        indexViews.add(view);
                    });
            root.put("indexes", indexViews);
            root.put("primaryKey", primaryKey(schema, columns));
        }
        return root;
    }

    private static List<String> primaryKey(TableSchema schema, List<ColumnInfo> columns) {
        if (schema.indexes() != null) {
            for (IndexInfo index : schema.indexes()) {
                if ("PRIMARY".equalsIgnoreCase(index.name())) {
                    return index.columns() == null ? List.of() : index.columns();
                }
            }
        }
        return columns.stream()
                .filter(column -> "PRI".equalsIgnoreCase(column.columnKey()))
                .sorted(Comparator.comparingInt(ColumnInfo::position))
                .map(ColumnInfo::name)
                .toList();
    }

    private static String checksum(Map<String, Object> canonical) {
        try {
            return TaskRepository.checksumOf(MAPPER.writeValueAsString(canonical));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("结构指纹序列化失败", e);
        }
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : (second == null ? "" : second);
    }
}
