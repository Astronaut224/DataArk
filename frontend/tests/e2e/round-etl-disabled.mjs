const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

await page.goto("http://127.0.0.1:5199/tasks", { timeout: 30000 });
await page.waitForTimeout(2500);

// 新建任务弹窗：ETL 开关不应出现（服务端 403 → 前端隐藏入口）
const newBtn = /\[ref=(\d+), loc=role:button\[name="新建任务"\]\]/.exec(await page.snapshot());
if (newBtn) {
  await page.click("@" + newBtn[1]);
  await page.waitForTimeout(2500);
}

const state = await page.evaluate(() => {
  const dialogs = [...document.querySelectorAll(".el-dialog")];
  const dlg = dialogs[dialogs.length - 1];
  return {
    dialogCount: dialogs.length,
    hasEtlSwitch: Boolean(dlg && dlg.querySelector("[data-test='etl-enabled-switch']")),
    hasEtlPanel: Boolean(dlg && dlg.querySelector("[data-test^='etl-panel-']")),
    dialogText: dlg ? dlg.innerText.replace(/\s+/g, " ").slice(0, 260) : null,
  };
});
console.log(JSON.stringify(state, null, 1));

// 关闭弹窗（取消），确认列表页仍可用（旧任务路径不受影响）
const cancel = await page.evaluate(() => {
  const dialogs = [...document.querySelectorAll(".el-dialog")];
  const dlg = dialogs[dialogs.length - 1];
  const button = dlg && [...dlg.querySelectorAll("button")].find((b) => b.innerText.trim() === "取消");
  if (button) { button.click(); return true; }
  return false;
});
await page.waitForTimeout(1200);
console.log("cancelClicked", cancel);
const listOk = await page.evaluate(() => ({
  rows: document.querySelectorAll(".el-table__row").length,
  hasNewButton: Boolean([...document.querySelectorAll("button")].find((b) => b.innerText.trim() === "新建任务")),
}));
console.log("listState", JSON.stringify(listOk));
