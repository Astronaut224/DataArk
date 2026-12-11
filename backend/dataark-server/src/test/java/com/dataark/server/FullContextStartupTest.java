package com.dataark.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.server.backfill.BackfillService;
import com.dataark.server.orchestration.OrchestrationService;
import com.dataark.server.task.TaskService;
import com.dataark.server.task.TaskSpecAssembler;
import com.dataark.server.task.etl.EtlGate;
import com.dataark.server.task.etl.EtlValidateService;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.TargetSource;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.ClassUtils;

/**
 * 完整 ApplicationContext 启动门禁（常规回归用）。
 *
 * <p>本用例**加载整个 Spring 上下文**（不是 {@code @WebMvcTest}/{@code @MybatisTest}
 * 之类的切片），不 mock 任何业务 bean，也不替换被测 bean。外部依赖按仓库既有做法隔离：
 * {@code test} profile 用临时 SQLite 文件（{@code application-test.yml}），不连真实
 * MySQL/Doris/Flink。
 *
 * <p>为什么需要它：本仓库已**两次**因为 Spring 组件有多个构造器却没标 {@code @Autowired}
 * 导致真实上下文整体启动失败（{@code TaskSpecAssembler}、{@code BackfillService}），
 * 而直接 {@code new} 对象的单元测试全绿——这个坑只有真正启动上下文才暴露。
 * 静态门禁 {@code tests/ci/check-spring-constructors.sh} 负责事前拦截，本用例负责
 * 「装配真的能成立」的事后验证，两者互补：脚本可能被绕过（反射注册、@Bean 手工装配），
 * 而上下文启动不会骗人。
 *
 * <p>断言分两层：
 * <ol>
 *   <li>上下文能启动，且关键 bean 都能从容器里取到；</li>
 *   <li>这些 bean 的 {@code final} 字段（= 构造器注入的依赖）都不是 null。
 *       第二层专门针对「Spring 静默选中了无参/兼容构造器」这种**不报错但依赖全 null**
 *       的失败形态。</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
class FullContextStartupTest {

    /**
     * 必须能从容器取到的关键 bean。前 5 个是门禁要求；{@code TaskSpecAssembler} 是
     * 第一次事故的当事类，一并纳入（它是 {@code TaskService} 的依赖）。
     */
    private static final List<Class<?>> REQUIRED_BEANS = List.of(
            TaskService.class,
            BackfillService.class,
            OrchestrationService.class,
            EtlGate.class,
            EtlValidateService.class,
            TaskSpecAssembler.class);

    @Autowired
    private ApplicationContext context;

    @Test
    @DisplayName("完整上下文能启动，且关键 bean 均已装配（依赖非 null）")
    void fullContextStartsAndKeyBeansAreWired() {
        // 上下文真起来了：容器里有 bean 定义，且本类自身就是被它注入的
        assertThat(context).as("ApplicationContext 未注入，说明上下文没有启动").isNotNull();
        assertThat(context.getBeanDefinitionCount())
                .as("容器里没有任何 bean 定义，不是完整上下文")
                .isPositive();

        for (Class<?> beanType : REQUIRED_BEANS) {
            String label = beanType.getSimpleName();
            String[] beanNames = context.getBeanNamesForType(beanType);
            assertThat(beanNames)
                    .as("关键 bean %s 不在容器里（上下文启动成功但该组件没被注册）", label)
                    .isNotEmpty();

            Object bean = context.getBean(beanType);
            assertThat(bean).as("容器返回的 %s 为 null", label).isNotNull();
            assertConstructorDependenciesWired(label, bean);
        }
    }

    /**
     * 校验 bean 的实例 {@code final} 字段全非 null。
     *
     * <p>构造器注入的依赖都是 {@code final}；只要 Spring 选中的是**无参/兼容构造器**，
     * 这些字段就会是 null——此时上下文启动是「成功」的，故障要等到调用才 500。
     * 用反射读一遍，能在启动阶段就把这种半装配状态判红。
     *
     * <p>两个必要处理：
     * <ul>
     *   <li>先解包 AOP 代理（{@link Advised#getTargetSource()}）。{@code @Transactional}
     *       的 bean 拿到的是 CGLIB 代理；类没有无参构造时 Spring 用 Objenesis 造代理，
     *       代理实例自己的字段从未赋值，真实依赖在 target 上——直接读代理会全是 null；</li>
     *   <li>{@link ClassUtils#getUserClass} 取用户类，避免读到代理生成的字段。</li>
     * </ul>
     */
    private static void assertConstructorDependenciesWired(String label, Object bean) {
        Object target = unwrapAopProxy(label, bean);
        Class<?> userClass = ClassUtils.getUserClass(target);
        for (Field field : userClass.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
                continue;
            }
            if (field.getType().isPrimitive()) {
                continue;
            }
            field.setAccessible(true);
            Object value;
            try {
                value = field.get(target);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(
                        String.format("无法读取 %s#%s，反射失败", label, field.getName()), e);
            }
            assertThat(value)
                    .as("%s#%s 是构造器注入的依赖却为 null：Spring 很可能选中了无参/兼容构造器"
                            + "（多构造器必须在注入构造器上标 @Autowired）",
                            label, field.getName())
                    .isNotNull();
        }
    }

    /** 解包 Spring AOP 代理，取回真实 target（不是 mock：target 就是容器里那个业务对象）。 */
    private static Object unwrapAopProxy(String label, Object bean) {
        if (!(bean instanceof Advised advised)) {
            return bean;
        }
        try {
            TargetSource targetSource = advised.getTargetSource();
            Object target = targetSource.getTarget();
            assertThat(target)
                    .as("%s 是 AOP 代理，但取不到真实 target（无法校验构造器注入）", label)
                    .isNotNull();
            return target;
        } catch (Exception e) {
            throw new IllegalStateException(
                    String.format("解包 %s 的 AOP 代理失败", label), e);
        }
    }
}
