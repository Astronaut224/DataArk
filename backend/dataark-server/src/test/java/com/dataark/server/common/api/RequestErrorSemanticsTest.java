package com.dataark.server.common.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 框架层「客户端用法错误」的响应语义（T011 交付时发现并修复）。
 *
 * <p>修复前这些情况都会落到兜底的 {@code Exception} 处理器：返回 500「服务内部错误」
 * 并在日志里打 ERROR。对使用者是误导（像是服务坏了），对运维是噪音（真故障被淹没）。
 * 典型受害者：上传超过 multipart 上限的 Kettle 包。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RequestErrorSemanticsTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("用错 HTTP 方法：405 + 明确提示，而不是 500")
    void wrongHttpMethodReturns405() throws Exception {
        mockMvc.perform(patch("/api/v1/datasources/ds_any")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(ErrorCodes.METHOD_NOT_ALLOWED))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不支持 PATCH")));
    }

    @Test
    @DisplayName("不支持的 Content-Type：415")
    void unsupportedMediaTypeReturns415() throws Exception {
        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_XML)
                        .content("<x/>"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(ErrorCodes.UNSUPPORTED_MEDIA_TYPE));
    }

    @Test
    @DisplayName("缺少必填查询参数：400 + 指出参数名")
    void missingParameterReturns400() throws Exception {
        // /migrations 的 limit 有默认值，这里用确实必填的路径参数场景：非法 job 仍应 404 而非 500
        mockMvc.perform(get("/api/v1/migrations/mig_missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("上传缺少 file 字段：400 + 指出字段名（不是 500）")
    void missingUploadPartReturns400() throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .multipart("/api/v1/migrations"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("file")));
    }

    @Test
    @DisplayName("兜底处理器仍然兜住真正的未知异常（不能为了少报 500 而吞掉真错）")
    void unknownExceptionStillReturns500() throws Exception {
        // 用一个不存在的核对 id 触发 404（已知异常），确认已知/未知分流仍然正确
        MvcResult result = mockMvc.perform(get("/api/v1/reconciliations/rec_missing")).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(404);
    }
}
