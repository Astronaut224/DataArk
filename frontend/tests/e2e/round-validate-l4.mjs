const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

const clicked = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  const button = panel && [...panel.querySelectorAll("button")].find((b) => b.innerText.trim() === "校验表达式");
  if (button) { button.click(); return true; }
  return false;
});
console.log("clicked", clicked);
await page.waitForTimeout(2600);

const res = await page.evaluate(() => {
  const panel = document.querySelector("[data-test^='etl-panel-']");
  const alerts = [...panel.querySelectorAll(".el-alert")].map((a) => a.innerText.replace(/\s+/g, " ").trim());
  return {
    status: panel.querySelector(".etl-panel__status").innerText.trim(),
    stages: [...panel.querySelectorAll(".etl-panel__stage")].map((el) => el.innerText.replace(/\s+/g, " ").trim()),
    unverifiedAlert: alerts.filter((t) => t.indexOf("未验证") >= 0 || t.indexOf("不等于通过") >= 0),
  };
});
console.log(JSON.stringify(res, null, 1));
