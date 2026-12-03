package com.dataark.server.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 契约漂移门禁：控制器暴露的接口必须与 {@code docs/openapi/dataark-api-v1.yaml} 对齐。
 *
 * <p>背景（B63）：本项目先做后端契约与测试、再做 UI，但 OpenAPI 曾长期停在 T002，
 * 结果保存点（B03）与编排（B18）共 9 个操作在控制器、{@code docs/API.md} 里都有，
 * 唯独契约文件里没有——前端照着契约生成/对接就会漏掉整块功能。
 * 光靠"下次记得改"没有约束力，所以把规则做成了测试：
 *
 * <ul>
 *   <li><b>控制器 → 契约</b>：每个 {@code /api} 映射都必须在 OpenAPI 里有对应 path；</li>
 *   <li><b>契约 → 控制器</b>：契约里声明的 path 必须真实存在（防止契约领先于实现，
 *       例如 {@code docs/API.md} 曾把已实现接口留在"未实现"清单里）。</li>
 * </ul>
 *
 * <p>两条断言都带**自检**（扫到的数量下限）：否则一旦解析方式失效（路径变了、正则不匹配），
 * 比较会退化成"空集合 vs 空集合"而假通过——B08 的测量测试就踩过这个坑（ADR-0033）。
 *
 * <p>路径参数名不参与比较：控制器用 {@code {id}}、契约用 {@code {taskId}} 是允许的，
 * 统一归一化成 {@code {}} 再比，否则会把「名字不同」误报成「接口缺失」。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiContractTest {

    /** 契约文件相对仓库根目录的位置。 */
    private static final String CONTRACT = "docs/openapi/dataark-api-v1.yaml";

    /** 只关心业务 API；`/error` 之类的框架端点不属契约范围。 */
    private static final String API_PREFIX = "/api/";

    /** 路径参数：`{id}` / `{taskId}` 一律归一为 `{}`。 */
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{[^/}]+}");

    /** 契约里 path 的写法：components 之前、两个空格缩进、以 / 开头的键。 */
    private static final Pattern CONTRACT_PATH_LINE =
            Pattern.compile("^ {2}(/v1/[^:\\s]+):\\s*$", Pattern.MULTILINE);

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @Test
    @DisplayName("控制器暴露的 /api 路径都必须写进 OpenAPI 契约")
    void everyControllerPathIsDocumented() {
        Set<String> implemented = implementedPaths();
        // 自检：解析失效时不能静默通过
        assertThat(implemented)
                .as("没有扫到任何 /api 映射，说明测试本身不可信")
                .hasSizeGreaterThan(20);

        Set<String> documented = documentedPaths();
        Set<String> missing = new TreeSet<>(implemented);
        missing.removeAll(documented);

        assertThat(missing)
                .as("以下接口已在控制器中实现，但未写入 %s（前端按契约对接会漏掉它们）", CONTRACT)
                .isEmpty();
    }

    @Test
    @DisplayName("OpenAPI 里声明的每个 path 都必须有控制器实现")
    void everyDocumentedPathIsImplemented() {
        Set<String> documented = documentedPaths();
        assertThat(documented)
                .as("没有从 %s 解析出任何 path，说明测试本身不可信", CONTRACT)
                .hasSizeGreaterThan(20);

        Set<String> implemented = implementedPaths();
        Set<String> phantom = new TreeSet<>(documented);
        phantom.removeAll(implemented);

        assertThat(phantom)
                .as("以下路径写在 %s 里但没有对应接口（契约不得领先于实现）", CONTRACT)
                .isEmpty();
    }

    /** 从 Spring 的映射注册表里取实际暴露的路径（已去掉方法差异、已归一化参数名）。 */
    private Set<String> implementedPaths() {
        Set<String> paths = new LinkedHashSet<>();
        requestMappingHandlerMapping.getHandlerMethods().forEach((info, handler) -> {
            for (String pattern : info.getPatternValues()) {
                if (!pattern.startsWith(API_PREFIX)) {
                    continue;
                }
                paths.add(normalize(pattern));
            }
        });
        return paths;
    }

    /**
     * 解析契约里的 path。
     *
     * <p>刻意用逐行正则而不是引入 YAML 解析器：这里只需要"哪些 path 被声明了"这一条信息，
     * 多一个解析依赖反而多一处会漂移的地方。若文件结构变化（缩进/分节）导致解析不到，
     * 上面的数量自检会立即失败，不会静默放过。
     */
    private Set<String> documentedPaths() {
        Path file = repositoryRoot().resolve(CONTRACT);
        assertThat(Files.exists(file)).as("契约文件不存在：%s", file).isTrue();

        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String text = String.join("\n", lines);

        Set<String> paths = new LinkedHashSet<>();
        Matcher matcher = CONTRACT_PATH_LINE.matcher(text);
        while (matcher.find()) {
            // OpenAPI 的 servers.url 是 /api，契约里写相对路径，这里补回前缀再比较
            paths.add(normalize("/api" + matcher.group(1)));
        }
        return paths;
    }

    private static String normalize(String path) {
        return PATH_VARIABLE.matcher(path).replaceAll("{}");
    }

    /** 从当前模块目录向上找到仓库根（含 AGENTS.md 与 docs/ 的那一级）。 */
    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && current != null; i++) {
            if (Files.exists(current.resolve("AGENTS.md"))
                    && Files.isDirectory(current.resolve("docs"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到仓库根目录（应从 backend/dataark-server 向上找到含 AGENTS.md 的目录）");
    }
}
