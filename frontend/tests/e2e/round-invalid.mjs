const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

// 把顶层表达式改成"裸除法"：函数 → 运算（默认 ADD，再切 DIVIDE）
await page.click("css=[data-test^='etl-panel-'] .expr__kind >> nth=0");
await page.waitForTimeout(600);
await page.evaluate(() => {
  const poppers = [...document.querySelectorAll(".el-select-dropdown")].filter((p) => p.getBoundingClientRect().height > 0);
  for (const popper of poppers) {
    const item = [...popper.querySelectorAll(".el-select-dropdown__item")].find((i) => i.innerText.trim() === "运算");
    if (item) { item.click(); return; }
  }
});
await page.waitForTimeout(900);

await page.click("css=[data-test^='etl-panel-'] .expr__op >> nth=0");
await page.waitForTimeout(600);
await page.evaluate(() => {
  const poppers = [...document.querySelectorAll(".el-select-dropdown")].filter((p) => p.getBoundingClientRect().height > 0);
  for (const popper of poppers) {
    const item = [...popper.querySelectorAll(".el-select-dropdown__item")]
      .find((i) => i.innerText.indexOf("除") >= 0);
    if (item) { item.click(); return; }
  }
});
await page.waitForTimeout(1200);

await page.click("loc=role:button[name='校验表达式']");
await page.waitForTimeout(2200);

const res = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  return {
    status: panel.querySelector(".etl-panel__status") ? panel.querySelector(".etl-panel__status").innerText.trim() : null,
    problems: [...panel.querySelectorAll(".etl-panel__problems li")].map((li) => li.innerText.replace(/\s+/g, " ").trim()),
  };
});
console.log(JSON.stringify(res, null, 1));
