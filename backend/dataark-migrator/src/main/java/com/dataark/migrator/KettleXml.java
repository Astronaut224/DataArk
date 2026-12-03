package com.dataark.migrator;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * 加固后的 XML 解析入口（防 XXE）。
 *
 * <p>KJB/KTR 是上传文件，属于**不可信输入**。默认的 {@code DocumentBuilderFactory} 会解析 DOCTYPE
 * 与外部实体，攻击者可以借此读服务器文件（{@code file:///etc/passwd}）、发起内网请求（SSRF）
 * 或做十亿笑声攻击。这里一次性关掉所有相关开关，并加上体积/节点数/深度上限。
 *
 * <p>关掉的开关（缺一不可）：
 * <ul>
 *   <li>{@code disallow-doctype-decl}：直接拒绝 DOCTYPE，从源头挡掉实体注入；</li>
 *   <li>{@code external-general-entities} / {@code external-parameter-entities}：外部实体；</li>
 *   <li>{@code load-external-dtd}：外部 DTD；</li>
 *   <li>{@code XInclude}：XInclude 会引入外部文档；</li>
 *   <li>{@code expand-entity-references}：不展开实体引用（配合拒绝 DOCTYPE 双保险）。</li>
 * </ul>
 */
public final class KettleXml {

    /** 单个 XML 的最大字节数（KTR 通常几十 KB，5MB 已很宽松）。 */
    public static final int MAX_XML_BYTES = 5 * 1024 * 1024;
    /** 最大嵌套深度（十亿笑声攻击靠深度与实体展开）。 */
    public static final int MAX_DEPTH = 100;
    /** 最大元素节点数。 */
    public static final int MAX_NODES = 100_000;

    private KettleXml() {
    }

    public static Document parse(byte[] content) {
        if (content == null || content.length == 0) {
            throw KettleException.malformed("文件为空");
        }
        if (content.length > MAX_XML_BYTES) {
            throw KettleException.tooLarge("XML 超过 " + MAX_XML_BYTES / 1024 / 1024 + "MB 上限");
        }
        // 快速拒绝：DOCTYPE 一律不接受（比依赖解析器行为更直接，也便于给用户明确提示）
        String head = new String(content, 0, Math.min(content.length, 4096), java.nio.charset.StandardCharsets.UTF_8);
        if (head.toLowerCase(java.util.Locale.ROOT).contains("<!doctype")) {
            throw KettleException.insecure("文件包含 DOCTYPE 声明，为防 XXE 已拒绝解析");
        }

        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);
            // 不允许任何外部 access（JDK 自带属性，作为最后一道）
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

            DocumentBuilder builder = factory.newDocumentBuilder();
            // 不设置 EntityResolver：上面已禁用外部实体，这里再兜一层返回空源
            builder.setEntityResolver((publicId, systemId) -> {
                throw new org.xml.sax.SAXException("已禁用的外部实体引用：" + systemId);
            });
            Document document = builder.parse(new ByteArrayInputStream(content));
            guard(document.getDocumentElement(), 1, new int[] {0});
            return document;
        } catch (KettleException e) {
            throw e;
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("XML 解析器加固配置失败（不应发生）：" + e.getMessage(), e);
        } catch (SAXException | IOException e) {
            throw KettleException.malformed("XML 解析失败：" + firstLine(e.getMessage()));
        }
    }

    /** 深度/节点数上限：防止结构炸弹。 */
    private static void guard(Element element, int depth, int[] nodes) {
        if (depth > MAX_DEPTH) {
            throw KettleException.tooLarge("XML 嵌套深度超过 " + MAX_DEPTH);
        }
        if (++nodes[0] > MAX_NODES) {
            throw KettleException.tooLarge("XML 节点数超过 " + MAX_NODES);
        }
        NodeList children = element.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            Node child = children.item(index);
            if (child instanceof Element childElement) {
                guard(childElement, depth + 1, nodes);
            }
        }
    }

    /** 取直接子元素文本；不存在返回 null（Kettle 里大量「有就写没有就省」的节点）。 */
    public static String childText(Element parent, String name) {
        if (parent == null) {
            return null;
        }
        NodeList children = parent.getChildNodes();
        for (int index = 0; index < children.getLength(); index++) {
            Node child = children.item(index);
            if (child instanceof Element element && name.equals(element.getTagName())) {
                String text = element.getTextContent();
                return text == null ? null : text.trim();
            }
        }
        return null;
    }

    public static String childText(Element parent, String name, String fallback) {
        String value = childText(parent, name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "未知错误";
        }
        int index = message.indexOf('\n');
        String line = index < 0 ? message : message.substring(0, index);
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }
}
