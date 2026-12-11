const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

// 播种：直接写桩（模拟“此前已保存的 ETL 任务”），界面恢复路径已单独验证过
const seeded = await page.evaluate(async () => {
  const payload = {
    name: "L4未验证任务",
    sourceDatasourceId: "src-mysql",
    sinkDatasourceId: "sink-doris",
    serverId: "27000-27004",
    etlEnabled: true,
    tables: [{
      sourceTable: "shop.orders",
      sinkTable: "ods.orders",
      columns: [{ sourceColumn: "id", sinkColumn: "id" }],
      etl: {
        expressionAstVersion: 1,
        computedColumns: [{
          sinkColumn: "c_amount",
          expression: {
            type: "call", function: "ROUND",
            arguments: [
              { type: "binary", operator: "DIVIDE",
                left: { type: "column", name: "amount" },
                right: { type: "literal", kind: "number", value: "2" } },
              { type: "literal", kind: "number", value: "2" },
            ],
          },
          expressionText: "ROUND((amount / 2), 2)",
        }],
        filter: {
          expression: { type: "binary", operator: "GT",
            left: { type: "column", name: "qty" },
            right: { type: "literal", kind: "number", value: "0" } },
          expressionText: "(qty > 0)",
        },
      },
    }],
  };
  const res = await fetch("/api/v1/tasks", {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: "Bearer stub-token" },
    body: JSON.stringify(payload),
  });
  const body = await res.json();
  return { status: res.status, id: body.data && body.data.id };
});
console.log("seeded", JSON.stringify(seeded));

await page.goto("http://127.0.0.1:5199/tasks", { timeout: 30000 });
await page.waitForTimeout(2500);

const opened = await page.evaluate(() => {
  const first = document.querySelector(".el-table__row");
  const more = first ? [...first.querySelectorAll("button")].find((b) => b.innerText.trim() === "更多") : null;
  if (more) { more.click(); return true; }
  return false;
});
await page.waitForTimeout(1000);

const clicked = await page.evaluate(() => {
  const item = [...document.querySelectorAll(".el-dropdown-menu__item")]
    .filter((i) => i.getBoundingClientRect().height > 0)
    .find((i) => i.innerText.trim() === "编辑配置");
  if (item) { item.click(); return true; }
  return false;
});
await page.waitForTimeout(2500);

await page.evaluate(() => {
  const header = document.querySelector(".el-dialog .el-collapse-item__header");
  if (header) header.click();
});
await page.waitForTimeout(1500);

const before = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  return { panelPresent: Boolean(panel), status: panel && panel.querySelector(".etl-panel__status").innerText.trim() };
});
console.log("before validate", JSON.stringify(before));

const validateBtn = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  const button = panel && [...panel.querySelectorAll("button")].find((b) => b.innerText.trim() === "校验表达式");
  if (button) { button.click(); return true; }
  return false;
});
console.log("clicked validate", validateBtn);
await page.waitForTimeout(2500);

const after = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  const alerts = [...panel.querySelectorAll(".el-alert")].map((a) => a.innerText.replace(/\s+/g, " ").trim());
  return {
    status: panel.querySelector(".etl-panel__status").innerText.trim(),
    stages: [...panel.querySelectorAll(".etl-panel__stage")].map((el) => el.innerText.replace(/\s+/g, " ").trim()),
    unverifiedAlerts: alerts.filter((t) => t.indexOf("未验证") >= 0 || t.indexOf("不等于通过") >= 0),
  };
});
console.log(JSON.stringify(after, null, 1));
