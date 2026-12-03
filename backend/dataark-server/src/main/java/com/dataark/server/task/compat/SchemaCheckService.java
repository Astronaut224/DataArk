package com.dataark.server.task.compat;

import com.dataark.server.task.dto.SchemaCheckRequest;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.metadata.MetadataService;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 建任务前的「源表 ↔ 目标表」结构体检。
 *
 * <p>目标表往往是人工预建的，少列/窄列/非 UNIQUE KEY 这些问题在建任务时就能发现；
 * 逐表读取失败**不整体失败**——返回一条 ERROR 报告，让用户看到是哪张表、什么原因。
 */
@Service
public class SchemaCheckService {

    private static final Logger log = LoggerFactory.getLogger(SchemaCheckService.class);

    private final MetadataService metadataService;

    public SchemaCheckService(MetadataService metadataService) {
        this.metadataService = metadataService;
    }

    public List<SchemaCompatibility.Report> check(SchemaCheckRequest request) {
        List<SchemaCompatibility.Report> reports = new ArrayList<>();
        for (SchemaCheckRequest.TableCheck table : request.tables()) {
            String sourceTable = bareName(table.sourceTable());
            String sinkTable = bareName(table.sinkTable());
            try {
                TableSchema source = metadataService.readTable(request.sourceDatasourceId(), sourceTable);
                TableSchema sink = metadataService.readTable(request.sinkDatasourceId(), sinkTable);
                reports.add(SchemaCompatibility.compare(source, sink, table.columns()));
            } catch (RuntimeException e) {
                log.warn("结构体检读取失败 source={} sink={}: {}", sourceTable, sinkTable, e.getMessage());
                reports.add(new SchemaCompatibility.Report(
                        table.sourceTable(),
                        table.sinkTable(),
                        false,
                        List.of(new SchemaCompatibility.Issue(
                                SchemaCompatibility.Severity.ERROR,
                                "SCHEMA_READ_FAILED",
                                null,
                                "读取表结构失败：" + safeMessage(e)))));
            }
        }
        return List.copyOf(reports);
    }

    /** 任务里存的是 {@code db.table}；元数据读取只接受裸表名（库名取数据源配置）。 */
    static String bareName(String table) {
        if (table == null) {
            return "";
        }
        int dot = table.lastIndexOf('.');
        return dot >= 0 ? table.substring(dot + 1) : table;
    }

    private static String safeMessage(RuntimeException e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
