// Run against the isolated gateway fixture in docker-compose.e2e.yml. No bank credentials.
const { chromium } = require("playwright-core");
const assert = require("node:assert/strict");

(async () => {
  const browser = await chromium.launch({channel:"chrome"});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(8000);
    const origin = "http://127.0.0.1:" + (8091 + Number(process.env.E2E_PORT_OFFSET || 0));
    await page.route(origin + "/programs/**", route => {
      const url = new URL(route.request().url());
      url.searchParams.set("userId","studio-test");
      url.searchParams.set("roles","loyalty-readonly");
      return route.continue({url:url.href});
    });
    await page.goto(origin + "/policy-studio/index.html");
    await page.locator("#load").click();
    await page.locator("#status").filter({hasText:"Đã tải"}).waitFor();
    await page.locator("#shared summary").click();
    await page.locator("#factName").fill("unknown");
    await page.locator("#findFact").click();
    await page.locator("#factSummary").filter({hasText:"0 chính sách"}).waitFor();
    assert.equal(await page.locator("#sendUpgrade").isDisabled(), true);
    const when = page.getByLabel("when 1");
    const condition = "amount > 0 && (currency == 'VND' || currency == 'USD')";
    await when.fill(condition);
    await page.locator("#code").click();
    const spec = JSON.parse(await page.locator("#json").inputValue());
    assert.equal(spec.benefits[0].when, condition);
    spec.benefits[0].points = "amount / 50";
    await page.locator("#json").fill(JSON.stringify(spec));
    await page.locator("#simulate").click();
    await page.locator("#summary").filter({hasText:"300 điểm đổi thưởng"}).waitFor();
    const report = await page.locator("#result").innerText();
    await page.locator("#table").click();
    assert.equal(await when.inputValue(), condition);
    // Keep the repeat in flight so the first success cannot satisfy the second wait.
    let resume;
    const hold = new Promise(resolve => { resume = resolve; });
    await page.route("**/policies/simulate", async route => {
      await hold;
      await route.fallback();
    }, {times:1});
    await page.locator("#simulate").click();
    assert.equal(await page.locator("#save").isDisabled(), true);
    resume();
    await page.locator("#status").filter({hasText:"Đã mô phỏng"}).waitFor();
    assert.equal(await page.locator("#result").innerText(), report);
    const denied = page.waitForResponse(r => new URL(r.url()).pathname.endsWith("/rules") && r.request().method() === "POST");
    await page.locator("#save").click();
    assert.equal((await denied).status(), 403);
    await page.locator("#status.error").waitFor();
    await page.setViewportSize({width:390,height:844});
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
    console.log("PASS · Policy Studio · table / JSON / simulate / readonly / mobile");
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
