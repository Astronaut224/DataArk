const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

// 菜单项“编辑配置”在上一轮快照里是 ref=60；用 role 定位更稳
await page.click("loc=role:menuitem[name='编辑配置']");
await page.waitForSelector(".el-dialog", { timeout: 15000 });
await page.waitForTimeout(2000);

// 展开表映射折叠项（ETL 面板在里面）
await page.click("css=.el-dialog .el-collapse-item__header >> nth=0");
await page.waitForTimeout(1500);

const restored = await page.evaluate(() => {
  const dlg = document.querySelector(".el-dialog");
  const panel = dlg && dlg.querySelector("[data-test^='etl-panel-']");
  const switchEl = dlg && dlg.querySelector("[data-test='etl-enabled-switch']");
  return {
    switchOn: Boolean(switchEl && switchEl.className.indexOf("is-checked") >= 0),
    panelPresent: Boolean(panel),
    fields: panel ? [...panel.querySelectorAll(".expr__field input")].map((i) => i.value) : null,
    ops: panel ? [...panel.querySelectorAll(".expr__op input")].map((i) => i.value) : null,
    lits: panel ? [...panel.querySelectorAll(".expr__literal input")].map((i) => i.value) : null,
    kinds: panel ? [...panel.querySelectorAll(".expr__kind input")].map((i) => i.value) : null,
    targetColumn: panel ? [...panel.querySelectorAll("input[placeholder='目标表已有列']")].map((i) => i.value) : null,
    panelText: panel ? panel.innerText.replace(/\s+/g, " ").slice(0, 420) : null,
  };
});
console.log(JSON.stringify(restored, null, 1));
