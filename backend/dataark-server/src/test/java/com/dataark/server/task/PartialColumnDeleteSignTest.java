package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.task.spec.TaskSpecDocument;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * GL5 回归：部分列更新的 {@code columns} 白名单**必须**包含删除标记列。
 *
 * <p>为什么这条必须有单测：{@code columns} 是白名单，Flink CDC 的 Doris sink 把"删除"
 * 写进 {@code __DORIS_DELETE_SIGN__}；该列不在白名单里就被丢掉，"删"退化成"什么都没做"——
 * 行永久留在目标端且**不报错**。这是本项目最危险的一类缺陷（静默数据错误）。
 *
 * <p>真机依据（{@code tests/etl-g-gate/gl5-partial-delete-sign.py}）：
 * <ul>
 *   <li>Doris 禁止用户声明 {@code __DORIS_*} 列，但唯一键表自带隐藏删除标记列，无需 DDL；</li>
 *   <li>部分列更新 + {@code columns: id,__DORIS_DELETE_SIGN__} 能删行（3 行 → 2 行）；</li>
 *   <li>若目标表是 **sequence 表**，删除行还必须带 sequence 列的值，否则 Doris 报
 *       {@code Table xxx has sequence column, need to specify the sequence column}
 *       并丢弃这批——所以 sequence 列必须同时在映射列里（由
 *       {@code TaskSpecValidator} 与部分列守卫共同保证）。</li>
 * </ul>
 */
class PartialColumnDeleteSignTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static TaskSpecDocument document(boolean partial) throws Exception {
        String json = """
                {
                  "routes": [
                    {
                      "sourceTable": "s.orders",
                      "sinkTable": "d.orders",
                      "columns": [
                        {"sourceColumn": "id",  "sinkColumn": "id"},
                        {"sourceColumn": "qty", "sinkColumn": "qty"},
                        {"sourceColumn": "ver", "sinkColumn": "ver"}
                      ]
                    }
                  ],
                  "partialColumnUpdate": %s,
                  "sequenceColumn": "ver",
                  "etlRulesVersion": 1
                }
                """.formatted(partial);
        return MAPPER.readValue(json, TaskSpecDocument.class);
    }

    @Test
    @DisplayName("部分列更新：columns 白名单必须带 __DORIS_DELETE_SIGN__（否则 DELETE 静默丢失）")
    void columnsIncludeDeleteSign() throws Exception {
        Map<String, String> props = TaskSpecAssembler.partialUpdateProperties(document(true));

        assertThat(props).containsEntry("sink.properties.partial_columns", "true");
        assertThat(props.get("sink.properties.columns"))
                .as("删除标记列必须在白名单里，否则 DELETE 会被丢弃且不报错")
                .isEqualTo("id,qty,ver," + TaskSpecAssembler.DELETE_SIGN_COLUMN);
    }

    @Test
    @DisplayName("不开部分列更新时不下发这些属性（全列任务不应被影响）")
    void noPropertiesWhenFullColumns() throws Exception {
        assertThat(TaskSpecAssembler.partialUpdateProperties(document(false))).isEmpty();
    }

    @Test
    @DisplayName("删除标记常量就是 Doris 的内建列名（写错就等于没加）")
    void deleteSignConstant() {
        assertThat(TaskSpecAssembler.DELETE_SIGN_COLUMN).isEqualTo("__DORIS_DELETE_SIGN__");
    }
}
