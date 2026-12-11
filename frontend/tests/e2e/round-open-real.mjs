const task = await taskSpace("dataark etl browser verify");
const page = task.page("p1");

await page.goto("http://127.0.0.1:5199/tasks", { timeout: 30000 });
await page.waitForTimeout(2500);

const snap = await page.snapshot();
const moreRef = /\[ref=(\d+), loc=role:button\[name="更多"\]\]/.exec(snap);
console.log("moreRef", moreRef && moreRef[1]);
if (!moreRef) {
  console.log(snap.split("\n").filter((l) => l.indexOf("button") >= 0).slice(0, 12).join("\n"));
} else {
  await page.click("@" + moreRef[1]);
  await page.waitForTimeout(1200);
  const menuSnap = await page.snapshot();
  const editRef = /\[ref=(\d+), loc=role:menuitem\[name="编辑配置"\]\]/.exec(menuSnap);
  console.log("editRef", editRef && editRef[1]);
  if (editRef) {
    await page.click("@" + editRef[1]);
    await page.waitForTimeout(3000);
    const state = await page.evaluate(() => {
      const dialogs = [...document.querySelectorAll(".el-dialog")];
      const dlg = dialogs[dialogs.length - 1];
      const switchEl = dlg && dlg.querySelector("[data-test='etl-enabled-switch']");
      return {
        dialogCount: dialogs.length,
        switchPresent: Boolean(switchEl),
        switchOn: switchEl ? switchEl.className.indexOf("is-checked") >= 0 : null,
        collapseHeaders: dlg ? [...dlg.querySelectorAll(".el-collapse-item__header")].map((h) => h.innerText.replace(/\s+/g, " ").trim().slice(0, 40)) : [],
      };
    });
    console.log("state", JSON.stringify(state, null, 1));
    if (state.dialogCount > 0) {
      await page.click("css=.el-dialog .el-collapse-item__header >> nth=0");
      await page.waitForTimeout(1500);
      const panel = await page.evaluate(() => {
        const el = document.querySelector("[data-test^='etl-panel-']");
        return { present: Boolean(el), text: el ? el.innerText.replace(/\s+/g, " ").slice(0, 320) : null };
      });
      console.log("panel", JSON.stringify(panel, null, 1));
    }
  }
}
