package com.dataark.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.dataark.engine.etl.L4Validator;
import com.dataark.server.task.etl.EtlProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EtlL4ConfigTest {

    @Test
    @DisplayName("启动时 ETL 关闭也装配校验器：运行时打开开关不会被启动期占位实现卡住")
    void assemblesValidatorEvenWhenStartupSwitchIsOff() {
        L4Validator supplied = mock(L4Validator.class);

        L4Validator validator = EtlL4Config.validatorFrom(
                () -> supplied, new EtlProperties(false, "required"));

        assertThat(validator).isSameAs(supplied);
        verify(supplied, org.mockito.Mockito.never()).validateProjection(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("依赖缺失时工厂返回的不可用实现原样保留，不会被启动开关改写为通过")
    void keepsUnavailableValidatorFromFactory() {
        L4Validator unavailable = L4Validator.unavailable();

        L4Validator validator = EtlL4Config.validatorFrom(
                () -> unavailable, new EtlProperties(false, "required"));

        assertThat(validator).isSameAs(unavailable);
    }
}
