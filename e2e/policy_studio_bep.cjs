// Gateway and IAM are live in the controls matrix. Only the embedding page is a fixture.
const { chromium } = require("playwright-core");
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");

(async () => {
  const { origin, maker, reader } = JSON.parse(readFileSync(0, "utf8"));
  const browser = await chromium.launch({ channel: "chrome" });
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(10000);
    const studio = origin + "/policy-studio/index.html";
    const leaked = [];
    page.on("request", request => {
      const data = request.url() + (request.postData() || "");
      if ([maker, reader].some(token => data.includes(token))) leaked.push(request.method());
    });
    async function open(surface, token) {
      await surface.locator("#token").fill(token);
      await surface.locator("#load").click();
      await surface.locator("#status").filter({ hasText: "Đã tải" }).waitFor();
    }
    await page.goto(studio);
    await open(page, maker);
    await page.getByLabel("when 1").fill("amount >= 1 && (merchantId != '001')");
    await page.locator("#code").click();
    const draft = JSON.parse(await page.locator("#json").inputValue());
    const saved = page.waitForResponse(r => r.url().endsWith("/programs/1/rules") && r.request().method() === "POST");
    await page.locator("#save").click();
    const response = await saved;
    assert.equal(response.status(), 201);
    const rule = await response.json();
    assert.deepEqual(rule.dslJson, draft);
    await page.route(origin + "/fixture/bep", route => route.fulfill({
      contentType: "text/html", body: '<iframe src="/policy-studio/index.html"></iframe>'
    }));
    await page.goto(origin + "/fixture/bep");
    const embedded = page.frameLocator("iframe");
    await open(embedded, reader);
    await embedded.locator("#versions").selectOption(String(rule.ruleId));
    await embedded.locator("#code").click();
    assert.deepEqual(JSON.parse(await embedded.locator("#json").inputValue()), draft);
    const denied = page.waitForResponse(r => r.url().endsWith("/programs/1/rules") && r.request().method() === "POST");
    await embedded.locator("#save").click();
    assert.equal((await denied).status(), 403);
    await embedded.locator("#program").fill("2");
    const outside = page.waitForResponse(r => r.url().endsWith("/programs/2/rules"));
    await embedded.locator("#load").click();
    assert.equal((await outside).status(), 403);
    assert.equal(await embedded.locator("#versions option").count(), 1);
    assert.deepEqual(await page.evaluate(() => [localStorage.length, sessionStorage.length]), [0, 0]);
    assert.deepEqual(leaked, []);
  } finally { await browser.close(); }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
