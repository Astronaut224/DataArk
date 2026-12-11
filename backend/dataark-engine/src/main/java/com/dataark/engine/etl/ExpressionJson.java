package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.BinaryOperator;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 表达式 AST 的 JSON 编解码（**执行配置的唯一真实来源**）。
 *
 * <p>为什么持久化 AST 而不是 SQL 文本（ADR-0061 决策 1、ETL-P2-DESIGN §1.2）：
 * 文本会在下次解析时被重新解释，历史快照就失去"当时校验通过"的意义；
 * AST JSON 的节点集合本身就是白名单，未知节点直接拒绝。
 *
 * <p>**白名单驱动**：{@code type} 只允许 {@code column|literal|cast|call|binary|case}，
 * {@code function} 只允许 {@link FunctionRegistry} 里的函数，未知一律抛
 * {@link ExpressionJsonException}——不允许"尽力而为"地猜。
 *
 * <p>**版本化**：报文里带 {@code astVersion}。当前只支持
 * {@link #CURRENT_AST_VERSION}；更高版本直接拒绝，避免旧代码用旧语义解释新结构。
 * 将来升级时在这里加"旧版本 → 新版本"的显式迁移分支，而不是放宽解析。
 *
 * <p>**资源上限**：节点数与嵌套深度都有上限，防止恶意/误操作配置把校验拖死。
 */
public final class ExpressionJson {

    /** 当前 AST 结构版本。结构一旦变化必须自增，并补迁移分支。 */
    public static final int CURRENT_AST_VERSION = 1;

    /** 单条表达式的节点数上限（含嵌套）。 */
    static final int MAX_NODES = 200;

    /** 嵌套深度上限。 */
    static final int MAX_DEPTH = 20;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private ExpressionJson() {
    }

    /** 编解码失败：{@code code} 是稳定问题码，{@code message} 面向用户。 */
    public static final class ExpressionJsonException extends RuntimeException {

        private final String code;

        public ExpressionJsonException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    // ---------------------------------------------------------------- 编码

    /** AST → JSON（确定性输出：同一定义得到同一份 JSON）。 */
    public static ObjectNode toJson(Expression expression) {
        return encode(expression, 0);
    }

    private static ObjectNode encode(Expression expression, int depth) {
        if (depth > MAX_DEPTH) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "表达式嵌套过深（上限 " + MAX_DEPTH + " 层）");
        }
        ObjectNode node = NODES.objectNode();
        if (expression instanceof ColumnRef column) {
            node.put("type", "column");
            node.put("name", column.name());
            return node;
        }
        if (expression instanceof Literal literal) {
            node.put("type", "literal");
            if (literal.value() instanceof BigDecimal number) {
                // 用字符串承载，避免 double 往返丢精度
                node.put("kind", "number");
                node.put("value", number.toPlainString());
            } else {
                node.put("kind", "text");
                node.put("value", literal.text());
            }
            return node;
        }
        if (expression instanceof Cast cast) {
            node.put("type", "cast");
            node.set("operand", encode(cast.operand(), depth + 1));
            putType(node, cast.type());
            return node;
        }
        if (expression instanceof Call call) {
            node.put("type", "call");
            node.put("function", call.function().toUpperCase(Locale.ROOT));
            ArrayNode arguments = node.putArray("arguments");
            for (Expression argument : call.arguments()) {
                arguments.add(encode(argument, depth + 1));
            }
            return node;
        }
        if (expression instanceof BinaryExpr binary) {
            node.put("type", "binary");
            node.put("operator", binary.operator().name());
            node.set("left", encode(binary.left(), depth + 1));
            node.set("right", encode(binary.right(), depth + 1));
            return node;
        }
        if (expression instanceof CaseWhen caseWhen) {
            node.put("type", "case");
            ArrayNode branches = node.putArray("branches");
            for (CaseWhen.Branch branch : caseWhen.branches()) {
                ObjectNode branchNode = branches.addObject();
                branchNode.set("when", encode(branch.condition(), depth + 1));
                branchNode.set("then", encode(branch.result(), depth + 1));
            }
            if (caseWhen.otherwise() != null) {
                node.set("otherwise", encode(caseWhen.otherwise(), depth + 1));
            }
            return node;
        }
        throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX,
                "不支持编码的表达式节点：" + expression.getClass().getSimpleName());
    }

    private static void putType(ObjectNode node, SqlType type) {
        node.put("target", type.kind().name());
        switch (type.kind()) {
            case DECIMAL -> {
                node.put("precision", type.precision());
                node.put("scale", type.scale());
            }
            case STRING -> node.put("length", type.precision());
            default -> {
                // INT/BIGINT/BOOLEAN 不带精度
            }
        }
    }

    // ---------------------------------------------------------------- 解码

    /**
     * JSON → AST。
     *
     * @param node       表达式节点
     * @param astVersion 报文声明的结构版本
     */
    public static Expression fromJson(JsonNode node, int astVersion) {
        if (astVersion != CURRENT_AST_VERSION) {
            throw new ExpressionJsonException("E300",
                    "不支持的表达式结构版本 " + astVersion + "（当前只支持 " + CURRENT_AST_VERSION + "）；"
                            + "请升级平台后再打开该任务，旧代码不会猜测新结构");
        }
        int[] budget = {MAX_NODES};
        return decode(node, 0, budget);
    }

    private static Expression decode(JsonNode node, int depth, int[] budget) {
        if (depth > MAX_DEPTH) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "表达式嵌套过深（上限 " + MAX_DEPTH + " 层）");
        }
        if (budget[0]-- <= 0) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "表达式节点过多（上限 " + MAX_NODES + " 个）");
        }
        if (node == null || !node.isObject()) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "表达式节点必须是对象");
        }
        String type = text(node, "type");
        return switch (type) {
            case "column" -> new ColumnRef(text(node, "name"));
            case "literal" -> decodeLiteral(node);
            case "cast" -> new Cast(decode(node.get("operand"), depth + 1, budget), decodeType(node));
            case "call" -> decodeCall(node, depth, budget);
            case "binary" -> new BinaryExpr(decodeOperator(text(node, "operator")),
                    decode(node.get("left"), depth + 1, budget),
                    decode(node.get("right"), depth + 1, budget));
            case "case" -> decodeCase(node, depth, budget);
            default -> throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX,
                    "不支持的表达式节点类型 `" + type + "`（只允许 column/literal/cast/call/binary/case）");
        };
    }

    private static Literal decodeLiteral(JsonNode node) {
        String kind = node.has("kind") ? text(node, "kind") : "number";
        String value = text(node, "value");
        if ("text".equals(kind)) {
            return Literal.of(value);
        }
        if (!"number".equals(kind)) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX,
                    "字面量 kind 只允许 number/text，实际 `" + kind + "`");
        }
        try {
            return Literal.of(new BigDecimal(value));
        } catch (NumberFormatException e) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "数值字面量格式非法：" + value);
        }
    }

    private static Call decodeCall(JsonNode node, int depth, int[] budget) {
        String function = text(node, "function").toUpperCase(Locale.ROOT);
        // 白名单校验在这里就做一次：函数名就是 AST 的节点集合之一
        if (FunctionRegistry.find(function).isEmpty()) {
            throw new ExpressionJsonException(TypeIssue.Issues.FUNCTION_NOT_ALLOWED,
                    "函数 " + function + " 不在白名单（允许：" + FunctionRegistry.allowedNames() + "）");
        }
        JsonNode argumentsNode = node.get("arguments");
        if (argumentsNode == null || !argumentsNode.isArray()) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, function + " 缺少 arguments 数组");
        }
        List<Expression> arguments = new ArrayList<>();
        for (JsonNode argument : argumentsNode) {
            arguments.add(decode(argument, depth + 1, budget));
        }
        return new Call(function, arguments);
    }

    private static CaseWhen decodeCase(JsonNode node, int depth, int[] budget) {
        JsonNode branchesNode = node.get("branches");
        if (branchesNode == null || !branchesNode.isArray() || branchesNode.isEmpty()) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "CASE 至少需要一个 branches 分支");
        }
        List<CaseWhen.Branch> branches = new ArrayList<>();
        for (JsonNode branchNode : branchesNode) {
            branches.add(new CaseWhen.Branch(
                    decode(branchNode.get("when"), depth + 1, budget),
                    decode(branchNode.get("then"), depth + 1, budget)));
        }
        Expression otherwise = node.hasNonNull("otherwise")
                ? decode(node.get("otherwise"), depth + 1, budget)
                : null;
        return new CaseWhen(branches, otherwise);
    }

    private static SqlType decodeType(JsonNode node) {
        String target = text(node, "target").toUpperCase(Locale.ROOT);
        try {
            return switch (target) {
                case "INT" -> SqlType.intType();
                case "BIGINT" -> SqlType.bigint();
                case "DECIMAL" -> SqlType.decimal(intField(node, "precision"), intField(node, "scale"));
                case "STRING", "VARCHAR" -> SqlType.string(intField(node, "length"));
                case "BOOLEAN" -> SqlType.bool();
                default -> throw new ExpressionJsonException(TypeIssue.Issues.CAST_TYPE_NOT_ALLOWED,
                        "不支持的目标类型 `" + target + "`");
            };
        } catch (IllegalArgumentException e) {
            // SqlType 的构造约束（如 DECIMAL(p,s) 越界）在这里转成稳定问题码
            throw new ExpressionJsonException(TypeIssue.Issues.CAST_TYPE_NOT_ALLOWED,
                    "目标类型参数非法：" + target + "（" + e.getMessage() + "）");
        }
    }

    private static BinaryOperator decodeOperator(String value) {
        try {
            return BinaryOperator.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX,
                    "不支持的运算符 `" + value + "`（只允许 + - * / = <> < <= > >= AND OR 对应的枚举名）");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "缺少字符串字段 `" + field + "`");
        }
        return value.asText();
    }

    private static int intField(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.canConvertToInt()) {
            throw new ExpressionJsonException(TypeIssue.Issues.SYNTAX, "缺少整数字段 `" + field + "`");
        }
        return value.asInt();
    }
}
