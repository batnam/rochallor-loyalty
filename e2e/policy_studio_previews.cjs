// Exercise the actual Studio page with deliberately reordered replies. No gateway or credentials.
const { chromium } = require("playwright-core");
const assert = require("node:assert/strict");
const path = require("node:path");

(async () => {
  const browser = await chromium.launch({channel:"chrome"});
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(5000);
    const root = path.join(__dirname, "../src/loyalty-admin-bff/src/main/resources/static/policy-studio");
    await page.route("http://studio.test/policy-studio/*", route =>
      route.fulfill({path:path.join(root, path.basename(route.request().url()))}));
    await page.goto("http://studio.test/policy-studio/index.html");
    const field = id => page.locator("#" + id);
    // Await the click handler itself so even a discarded reply has finished before assertions.
    const click = id => field(id).evaluate(button => button.onclick());
    const modules = [{id:"card", version:1, digest:"one"}, {id:"card", version:2, digest:"two"}];
    await page.route("**/modules", route => route.fulfill({json:[]}));
    await page.route("**/modules/catalog", route => route.fulfill({json:modules}));
    await page.route("**/policies/dependencies?*", route => route.fulfill({json:[
      {ruleId:1,version:1,status:"DRAFT",fact:{name:"score",version:1}}
    ]}));
    const report = {evaluated:1,totalRedeemable:10,totalQualifying:10,missing:0,affectedMembers:1,
      samples:[{grants:{a:10}}],modules:[{}]};
    await page.route("**/policies/simulate", route => route.fulfill({json:report}));
    const hold = async (id, endpoint) => {
      let received, timer;
      const request = new Promise((resolve, reject) => {
        received = resolve;
        timer = setTimeout(() => reject(Error("No request from " + id)), 5000);
      });
      await page.route("**/policies/" + endpoint, route => received(route), {times:1});
      const done = click(id);
      const route = await request.finally(() => clearTimeout(timer));
      return async response => { await route.fulfill(response); await done; };
    };

    const simulation = await hold("simulate","simulate");
    await field("samples").fill('[{"facts":{"amount":100}}]');
    await simulation({json:report});
    assert.equal(await field("summary").innerText(), "");
    assert.equal(await field("result").innerText(), "");
    assert.equal(await field("save").isDisabled(), false);
    const stale = await hold("simulate","simulate");
    await field("samples").fill('[{"facts":{"amount":200}}]');
    const current = await hold("simulate","simulate");
    await stale({status:400,json:{detail:"stale failure"}});
    assert.equal(await field("save").isDisabled(), true);
    assert.equal(await field("status").innerText(), "Đang mô phỏng…");
    await current({json:report});
    assert.match(await field("summary").innerText(), /10 điểm đổi thưởng/);

    await field("mode").selectOption("history");
    await field("from").fill("2026-01-01T00:00");
    await field("to").fill("2026-02-01T00:00");
    const historical = await hold("simulate","simulate");
    await field("from").fill("2026-01-02T00:00");
    await historical({json:report});
    assert.equal(await field("summary").innerText(), "");
    await field("mode").selectOption("samples");

    await click("inspect");
    await field("module").selectOption("one");
    await field("compareModule").selectOption("two");
    const comparison = await hold("compare","simulate");
    await field("compareModule").selectOption("one");
    await comparison({json:report});
    assert.equal(await field("comparison").innerText(), "");

    await field("shared").locator("summary").click();
    await field("factName").fill("oldScore");
    const dependencies = await hold("findFact","dependencies?*");
    await field("factName").fill("score");
    await dependencies({json:[{ruleId:2,version:1,status:"DRAFT",fact:{name:"oldScore",version:1}}]});
    assert.equal(await field("dependencies").locator("option").count(), 0);
    await click("findFact");
    assert.equal(JSON.parse(await field("replacement").inputValue()).version, 2);
    const lookup = await hold("findFact","dependencies?*");
    const edit = '{"name":"score","version":2,"expression":"amount / 2"}';
    await field("replacement").fill(edit);
    await lookup({json:[{ruleId:1,version:1,status:"DRAFT",fact:{name:"score",version:1}}]});
    assert.equal(await field("replacement").inputValue(), edit);
    await field("dependencies").selectOption({index:0});
    const old = await hold("previewUpgrade","upgrades");
    await field("replacement").fill('{"name":"score","version":3}');
    await old({json:{upgradeId:77}});
    assert.equal(await field("impact").innerText(), "");
    assert.equal(await field("sendUpgrade").isDisabled(), true);
    const first = await hold("previewUpgrade","upgrades");
    const last = await hold("previewUpgrade","upgrades");
    await last({json:{upgradeId:79}});
    await first({json:{upgradeId:78}});
    assert.equal(JSON.parse(await field("impact").innerText()).upgradeId, 79);
    assert.equal(await field("sendUpgrade").isEnabled(), true);
    const previousProgram = await hold("previewUpgrade","upgrades");
    await field("program").fill("2");
    await previousProgram({json:{upgradeId:80}});
    assert.equal(await field("impact").innerText(), "");
    assert.equal(await field("sendUpgrade").isDisabled(), true);
    assert.match(await field("status").innerText(), /Phiên đã thay đổi/);
    console.log("PASS · Policy Studio · delayed simulation, comparison and upgrade previews");
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
