package com.dataark.migrator;

import com.dataark.migrator.KettleModel.Connection;
import com.dataark.migrator.KettleModel.FieldMap;
import com.dataark.migrator.KettleModel.Hop;
import com.dataark.migrator.KettleModel.KettleFile;
import com.dataark.migrator.KettleModel.Kind;
import com.dataark.migrator.KettleModel.Step;
import java.util.ArrayList;
import java.util.List;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * KJB/KTR 解析器（只读）。
 *
 * <p><b>不执行任何内容</b>：SQL 只做文本分析（取表名/列名），脚本类步骤只记下类型与名字，
 * 原文不进入模型（{@link Step} 没有 script/command 字段）。
 */
public final class KettleParser {

    private KettleParser() {
    }

    /**
     * 解析单个文件。
     *
     * <p>通过根元素判定类型：
     * <ul>
     *   <li>{@code transformation} → 转换（KTR）</li>
     *   <li>{@code job} → 作业（KJB）</li>
     * </ul>
     */
    public static KettleFile parse(byte[] content, String fileName) {
        Document document = KettleXml.parse(content);
        Element root = document.getDocumentElement();
        String tag = root.getTagName();
        Kind kind;
        if ("transformation".equals(tag)) {
            kind = Kind.TRANSFORMATION;
        } else if ("job".equals(tag)) {
            kind = Kind.JOB;
        } else {
            throw KettleException.unsupported(
                    "不是 Kettle 文件（根元素 " + tag + "，期望 transformation 或 job）：" + fileName);
        }

        return new KettleFile(
                kind,
                KettleXml.childText(root, "name", stripExtension(fileName)),
                KettleXml.childText(root, "description", ""),
                parseConnections(root),
                kind == Kind.TRANSFORMATION ? parseSteps(root) : parseJobEntries(root),
                kind == Kind.TRANSFORMATION ? parseHops(root) : List.of());
    }

    private static List<Connection> parseConnections(Element root) {
        List<Connection> connections = new ArrayList<>();
        for (Element element : children(root, "connection")) {
            connections.add(new Connection(
                    KettleXml.childText(element, "name", ""),
                    KettleXml.childText(element, "type", ""),
                    KettleXml.childText(element, "server", KettleXml.childText(element, "host", "")),
                    KettleXml.childText(element, "port", ""),
                    KettleXml.childText(element, "database", ""),
                    KettleXml.childText(element, "username", "")));
        }
        return List.copyOf(connections);
    }

    /**
     * 解析转换里的步骤。
     *
     * <p><b>真实 Kettle 的 {@code <step>} 是 {@code <transformation>} 的直接子元素</b>，
     * 没有 {@code <steps>} 容器。早期实现只认 {@code <steps><step>}，导致真实 KTR
     * 解析出 0 个步骤、整条迁移链路都是空的（2026-11-30 用现场文件实测发现）。
     * 这里两种写法都接受：先找容器，容器不存在就把根下的 {@code <step>} 全收。
     */
    private static List<Step> parseSteps(Element root) {
        List<Step> steps = new ArrayList<>();
        Element stepsElement = firstChild(root, "steps");
        List<Element> stepElements = stepsElement == null
                ? children(root, "step")
                : children(stepsElement, "step");
        for (Element element : stepElements) {
            steps.add(new Step(
                    KettleXml.childText(element, "name", ""),
                    KettleXml.childText(element, "type", ""),
                    KettleXml.childText(element, "connection", ""),
                    KettleXml.childText(element, "sql", ""),
                    KettleXml.childText(element, "table", ""),
                    parseFieldMap(element)));
        }
        return List.copyOf(steps);
    }

    /**
     * 读取写入步骤的字段映射，兼容三种真实写法：
     *
     * <ol>
     *   <li>{@code <field><stream_name/><column_name/></field>} —— TableOutput 的直接子节点；</li>
     *   <li>{@code <fields><field><column_name/><stream_name/></field></fields>} ——
     *       TableOutput 勾选「指定数据库字段」（{@code specify_fields=Y}）时的写法；</li>
     *   <li>{@code <mapping><stream_name/><field_name/></mapping>} —— Doris Stream Loader 插件。</li>
     * </ol>
     *
     * <p>注意：字段映射是「目标列 ← 流字段」，命名在不同步骤里不一致
     * （column_name/field_name 都表示目标列），这里统一折算成 {@link FieldMap}。
     */
    private static List<FieldMap> parseFieldMap(Element step) {
        List<FieldMap> maps = new ArrayList<>();
        for (Element field : children(step, "field")) {
            addField(maps, field, "column_name", "stream_name");
        }
        Element fields = firstChild(step, "fields");
        if (fields != null) {
            for (Element field : children(fields, "field")) {
                addField(maps, field, "column_name", "stream_name");
            }
        }
        for (Element mapping : children(step, "mapping")) {
            addField(maps, mapping, "field_name", "stream_name");
        }
        return List.copyOf(maps);
    }

    private static void addField(List<FieldMap> target, Element element,
                                 String sinkTag, String streamTag) {
        String sinkColumn = KettleXml.childText(element, sinkTag, "").trim();
        if (sinkColumn.isEmpty()) {
            return;
        }
        String streamField = KettleXml.childText(element, streamTag, sinkColumn).trim();
        target.add(new FieldMap(sinkColumn, streamField.isEmpty() ? sinkColumn : streamField));
    }

    /**
     * KJB 的条目（entry）：只取名字与类型。
     *
     * <p>作业里真正的内容是「转换/作业/shell」等 entry，本阶段不做作业编排转换，
     * 因此只用来生成报告（告诉用户「这个 KJB 里有几个转换、几个 shell」）。
     */
    private static List<Step> parseJobEntries(Element root) {
        List<Step> entries = new ArrayList<>();
        for (Element element : children(root, "entries")) {
            for (Element entry : children(element, "entry")) {
                entries.add(new Step(
                        KettleXml.childText(entry, "name", ""),
                        KettleXml.childText(entry, "type", ""),
                        null,
                        null,
                        KettleXml.childText(entry, "filename", KettleXml.childText(entry, "transname", "")),
                        List.of()));
            }
        }
        return List.copyOf(entries);
    }

    private static List<Hop> parseHops(Element root) {
        List<Hop> hops = new ArrayList<>();
        Element hopsElement = firstChild(root, "order");
        if (hopsElement == null) {
            return List.of();
        }
        for (Element element : children(hopsElement, "hop")) {
            hops.add(new Hop(
                    KettleXml.childText(element, "from", ""),
                    KettleXml.childText(element, "to", "")));
        }
        return List.copyOf(hops);
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        if (parent == null) {
            return result;
        }
        NodeList nodes = parent.getChildNodes();
        for (int index = 0; index < nodes.getLength(); index++) {
            Node node = nodes.item(index);
            if (node instanceof Element element && tag.equals(element.getTagName())) {
                result.add(element);
            }
        }
        return result;
    }

    private static Element firstChild(Element parent, String tag) {
        List<Element> list = children(parent, tag);
        return list.isEmpty() ? null : list.get(0);
    }

    private static String stripExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }
}
