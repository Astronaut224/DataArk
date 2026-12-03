/**
 * SQL 补全用的 schema 构建（纯函数，可单测）。
 *
 * 为什么把这块从组件里抽出来：它决定了"补全提示准不准"，
 * 而准不准是纯字符串逻辑（哪些表出现在 FROM/JOIN 里、表有哪些列），
 * 不需要 DOM 也不需要 CodeMirror 就能验证。
 */

/** 补全时最多为多少个表预加载列：防止一条长 SQL 里出现十几张表把库打爆。 */
export const MAX_AUTO_LOADED_TABLES = 3;

const FROM_JOIN = /\b(?:from|join)\s+/gi;

/**
 * 从 `start` 开始读一个标识符链（`a`、`a.b`、`` `a`.`b` ``、`a."b"`），返回最后一段。
 *
 * 为什么不用一条正则搞定：`FROM ark_demo.orders` 如果只匹配 `[A-Za-z0-9_$]+`，
 * 拿到的是库名 `ark_demo` 而不是表名，补全就会去问一张不存在的表。
 */
function readIdentifierChain(sql: string, start: number): { name: string; end: number } | null {
  let index = start;
  let last: string | null = null;
  for (;;) {
    while (index < sql.length && /\s/.test(sql[index])) {
      index++;
    }
    const char = sql[index];
    let part: string | null = null;
    if (char === '`' || char === '"') {
      const close = sql.indexOf(char, index + 1);
      if (close < 0) {
        break;
      }
      part = sql.slice(index + 1, close);
      index = close + 1;
    } else if (/[A-Za-z0-9_$]/.test(char ?? '')) {
      const begin = index;
      while (index < sql.length && /[A-Za-z0-9_$]/.test(sql[index])) {
        index++;
      }
      part = sql.slice(begin, index);
    }
    if (part === null) {
      break;
    }
    last = part;
    while (index < sql.length && /\s/.test(sql[index])) {
      index++;
    }
    if (sql[index] === '.') {
      index++;
      continue;
    }
    break;
  }
  return last === null ? null : { name: last, end: index };
}

/**
 * 从 SQL 文本里提取 `FROM` / `JOIN` 后面的表名。
 *
 * 只做"够用"的解析，不追求完整语法树：
 * - 子查询（`FROM (` 开头）不猜别名，直接跳过；
 * - 支持反引号/双引号包裹与 `schema.table` 多段写法，取**最后一段**（平台数据源本来就绑定单个库）；
 * - 按出现顺序去重并限制数量。
 */
export function extractTableNames(sql: string, max: number = MAX_AUTO_LOADED_TABLES): string[] {
  const found: string[] = [];
  const seen = new Set<string>();
  FROM_JOIN.lastIndex = 0;
  let match: RegExpExecArray | null;
  while ((match = FROM_JOIN.exec(sql)) !== null) {
    const after = match.index + match[0].length;
    // `FROM (` 是派生表，别名无法可靠解析；JUMP 过去继续找下一个 FROM/JOIN
    if (sql.slice(after).trimStart().startsWith('(')) {
      continue;
    }
    const chain = readIdentifierChain(sql, after);
    if (!chain || seen.has(chain.name)) {
      continue;
    }
    seen.add(chain.name);
    found.push(chain.name);
    if (found.length >= max) {
      break;
    }
  }
  return found;
}

/**
 * 组装 CodeMirror `sql()` 需要的命名空间：`{ 表名: [列名…] }`。
 *
 * @param tables         数据源里的表名（没有列信息也保留：至少能提示表名）
 * @param columnsByTable 已加载到的列（按表名索引）
 */
export function buildSqlNamespace(
  tables: string[],
  columnsByTable: Record<string, string[]>,
): Record<string, readonly string[]> {
  const namespace: Record<string, readonly string[]> = {};
  for (const table of tables) {
    namespace[table] = columnsByTable[table] ?? [];
  }
  // 已加载列但不在 tables 列表里的表（例如刚切过来还没刷新表列表）也要给补全
  for (const [table, columns] of Object.entries(columnsByTable)) {
    if (!(table in namespace)) {
      namespace[table] = columns;
    }
  }
  return namespace;
}
