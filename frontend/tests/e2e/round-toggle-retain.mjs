const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

// 播种一个 ETL 任务
await page.goto("http://127.0.0.1:5199/tasks", { timeout: 30000 });
await page.waitForTimeout(2000);
await page.evaluate(async () => {
  await fetch("/api/v1/tasks", {
    method: "POST",
    headers: { "Content-Type": "application/json", Authorization: "Bearer stub-token" },
    body: JSON.stringify({
      name: "开关保留验证",
      sourceDatasourceId: "src-mysql",
      sinkDatasourceId: "sink-doris",
      serverId: "28000-28004",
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
    }),
  });
});
await page.reload();
await page.waitForTimeout(2500);

// 打开编辑
const snap = await page.snapshot();
const moreRef = /\[ref=(\d+), loc=role:button\[name="更多"\]\]/.exec(snap);
await page.click("@" + moreRef[1]);
await page.waitForTimeout(1000);
const menuSnap = await page.snapshot();
const editRef = /\[ref=(\d+), loc=role:menuitem\[name="编辑配置"\]\]/.exec(menuSnap);
await page.click("@" + editRef[1]);
await page.waitForTimeout(2500);
await page.click("css=.el-dialog .el-collapse-item__header >> nth=0");
await page.waitForTimeout(1500);

function read() {
  return page.evaluate(() => {
    const dlg = [...document.querySelectorAll(".el-dialog")].pop();
    const switchEl = dlg && dlg.querySelector("[data-test='etl-enabled-switch']");
    const panel = dlg && dlg.querySelector("[data-test^='etl-panel-']");
    return {
      switchOn: switchEl ? switchEl.className.indexOf("is-checked") >= 0 : null,
      panelPresent: Boolean(panel),
      target: panel ? [...panel.querySelectorAll("input[placeholder='目标表已有列']")].map((i) => i.value) : [],
      text: panel ? panel.innerText.replace(/\s+/g, " ").slice(0, 160) : null,
    };
  });
}

console.log("before toggle off", JSON.stringify(await read()));

// 关闭 ETL → 面板应消失
await page.evaluate(() => {
  const dlg = [...document.querySelectorAll(".el-dialog")].pop();
  const switchEl = dlg.querySelector("[data-test='etl-enabled-switch']");
  switchEl.click();
});
await page.waitForTimeout(1200);
console.log("after toggle off", JSON.stringify(await read()));

// 重新开启 → 同一会话内配置应仍然在（内存里没被清掉）
await page.evaluate(() => {
  const dlg = [...document.querySelectorAll(".el-dialog")].pop();
  const switchEl = dlg.querySelector("[data-test='etl-enabled-switch']");
  switchEl.click();
});
await page.waitForTimeout(1400);
await page.click("css=.el-dialog .el-collapse-item__header >> nth=0").catch(() => {});
await page.waitForTimeout(1200);
console.log("after toggle on", JSON.stringify(await read()));
