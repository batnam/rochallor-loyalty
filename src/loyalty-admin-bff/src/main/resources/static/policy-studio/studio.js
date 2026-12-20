"use strict";
const el = id => document.getElementById(id);
const pretty = value => JSON.stringify(value, null, 2);
const base = () => "/programs/" + Number(el("program").value);
const benefit = i => ({key:"base" + i, group:"regular", priority:i, when:"amount > 0", points:"amount / 100", balance:"BOTH"});
const initial = () => ({dslVersion:2, earnSource:"CARD_SPEND", groups:{regular:"STACK"}, benefits:[benefit(0)]});
let draft = initial(), rules = [], sources = [], selected, pending = [], context = 0;

function status(text, error = false) {
  el("status").textContent = text;
  el("status").classList.toggle("error", error);
}
function action(id, fn) {
  const button = el(id);
  button.onclick = async () => {
    try { await fn(); }
    catch (error) { status(error.message, true); }
  };
}
async function api(path, body, method = body ? "POST" : "GET", submissionKey) {
  const version = context;
  const headers = {"Content-Type":"application/json"};
  if (submissionKey) headers["Idempotency-Key"] = submissionKey;
  if (el("token").value) headers.Authorization = "Bearer " + el("token").value;
  const response = await fetch(".." + path, {method, headers, body:JSON.stringify(body), cache:"no-store", redirect:"error"});
  const data = await response.json().catch(() => null);
  if (version !== context) throw Error("Phiên đã thay đổi. Tải lại dữ liệu.");
  if (!response.ok || !data) throw Error(data?.detail || data?.code || "HTTP " + response.status);
  return data;
}
// A new request or an edit supersedes both results and errors for this preview.
const previews = new Map();
async function preview(id, request) {
  previews.set(id, request);
  try {
    const result = await request;
    if (previews.get(id) === request) return result;
  } catch (error) {
    if (previews.get(id) === request) throw error;
  } finally {
    if (previews.get(id) === request) previews.delete(id);
  }
}
function clearResults() {
  if (previews.delete("simulate")) {
    el("simulate").disabled = el("save").disabled = false;
    status("Dữ liệu đã thay đổi. Chạy thử lại.");
  }
  previews.delete("compare");
  el("comparison").textContent = "";
  el("result").textContent = el("summary").textContent = "";
}
function dirty() {
  clearResults();
  el("submit").disabled = true;
}
function reset() {
  context++;
  inspections = []; available = [];
  showCatalog([]);
  el("inspection").length = 0;
  el("moduleDetail").textContent = el("package").value = el("reason").value = el("json").value = "";
  el("samples").value = el("samples").defaultValue;
  clearDependencies();
  el("limits").hidden = true;
  el("limits").textContent = "";
  rules = []; sources = []; pending = []; selected = null;
  el("versions").length = 1;
  el("request").length = 0;
  el("flow").disabled = true;
  el("flowDetail").textContent = "";
  el("detail").textContent = el("receipt").textContent = el("event").value = "";
  el("approve").disabled = true;
  el("approval").value = el("start").value = "";
  el("source").replaceChildren(new Option("CARD_SPEND"));
  draft = initial();
  draw();
  dirty();
  status("Phiên đã thay đổi. Tải lại dữ liệu.");
}
el("program").oninput = el("token").oninput = reset;
function groups() {
  const box = el("groups");
  box.replaceChildren();
  for (const key of new Set(draft.benefits.map(row => row.group))) {
    if (!Object.hasOwn(draft.groups, key)) Object.defineProperty(draft.groups, key, {value:"STACK", enumerable:true, writable:true});
    const label = document.createElement("label"), input = document.createElement("select");
    label.textContent = key;
    for (const mode of ["STACK","BEST_OF","PRIORITY","EXCLUSIVE"]) input.add(new Option(mode));
    input.value = draft.groups[key];
    input.onchange = () => { draft.groups[key] = input.value; dirty(); };
    label.append(input);
    box.append(label);
  }
}
function draw() {
  el("raw").hidden = true;
  el("visual").hidden = false;
  el("table").setAttribute("aria-pressed","true");
  el("code").setAttribute("aria-pressed","false");
  el("source").value = draft.earnSource;
  el("module").value = draft.module?.digest ?? "";
  el("eligible").value = draft.eligibleWhen ?? "true";
  el("limit").value = draft.limit ?? "";
  el("window").value = draft.window ?? "DAY";
  el("split").value = draft.split ?? "PRIORITY";
  el("rows").replaceChildren();
  draft.benefits.forEach((row, index) => {
    const tr = el("rows").insertRow();
    for (const key of ["key","group","priority","when","points","balance"]) {
      const input = document.createElement(key === "balance" ? "select" : "input");
      if (key === "balance") for (const v of ["BOTH","QUALIFYING","REDEEMABLE"]) input.add(new Option(v));
      if (key === "priority") input.type = "number";
      if (key === "when") input.setAttribute("list","conditions");
      input.setAttribute("aria-label", key + " " + (index + 1));
      input.value = row[key] ?? "";
      input.oninput = () => {
        row[key] = key === "priority" ? input.valueAsNumber : input.value;
        if (key === "group") groups();
        dirty();
      };
      tr.insertCell().append(input);
    }
    const remove = document.createElement("button");
    remove.textContent = "Xóa";
    remove.disabled = draft.benefits.length === 1;
    remove.onclick = () => { draft.benefits.splice(index,1); dirty(); draw(); };
    tr.insertCell().append(remove);
  });
  groups();
}
for (const [id,key] of Object.entries({source:"earnSource",eligible:"eligibleWhen",limit:"limit",window:"window",split:"split"})) {
  el(id).oninput = () => {
    draft[key] = id === "limit" ? (el(id).value === "" ? null : el(id).valueAsNumber) : el(id).value;
    if (id === "source") delete draft.previousRuleId;
    dirty();
  };
}
el("start").oninput = el("json").oninput = dirty;
function read() {
  if (el("raw").hidden) return draft;
  const value = JSON.parse(el("json").value);
  if (value?.dslVersion !== 2 || !Array.isArray(value.benefits) || value.benefits.some(b => !b?.group)
      || !value.groups || typeof value.groups !== "object" || Array.isArray(value.groups)) throw Error("Kiểm tra groups và benefits của DSL v2.");
  return value;
}
action("add", () => { draft.benefits.push(benefit(1 + Math.max(-1,...draft.benefits.map(row => row.priority)))); dirty(); draw(); });
action("table", () => { draft = read(); draw(); });
action("code", () => {
  if (!el("raw").hidden) return;
  el("json").value = pretty(draft);
  el("visual").hidden = true;
  el("raw").hidden = false;
  el("code").setAttribute("aria-pressed","true");
  el("table").setAttribute("aria-pressed","false");
});
el("mode").onchange = () => {
  el("inputs").hidden = el("mode").value === "history";
  el("history").hidden = !el("inputs").hidden;
  dirty();
};
const instant = id => new Date(el(id).value).toISOString();
action("lookup", async () => {
  el("receipt").textContent = "";
  if (!el("event").value.trim()) throw Error("Nhập mã giao dịch.");
  const trace = await api(base()+"/policies/decisions?eventId=" + encodeURIComponent(el("event").value.trim()));
  el("receipt").textContent = pretty(trace);
  const review = trace.evidenceMissing || trace.module?.review;
  status("Phiên bản #" + trace.ruleId + " · " + trace.state + (review ? " · Cần tra soát" : ""), review);
});
el("samples").oninput = el("from").oninput = el("to").oninput = el("compareModule").onchange = clearResults;
action("compare", async () => {
  const policy = read(), samples = JSON.parse(el("samples").value);
  const other = available.find(m => m.digest === el("compareModule").value);
  if (!policy.module || !other || policy.module.digest === other.digest || el("mode").value !== "samples"
      || !Array.isArray(samples) || !samples.length || samples.length > 100) {
    throw Error("Chọn hai phiên bản khác nhau và nhập từ 1 đến 100 mẫu.");
  }
  el("comparison").textContent = "";
  const reports = await preview("compare", Promise.all([policy.module, other].map(module =>
    api(base()+"/policies/simulate", {policy:{...policy,module},campaignId:selected?.campaignId,samples}))));
  if (!reports) return;
  const [a, b] = reports;
  const points = row => Object.values(row.grants).reduce((x,y) => x + y, 0);
  el("comparison").textContent = pretty(a.samples.map((row,i) => ({
    before:a.modules[i], after:b.modules[i], grantsBefore:row.grants, grantsAfter:b.samples[i].grants,
    delta:points(b.samples[i]) - points(row)
  })));
  status("Đã so sánh " + a.evaluated + " mẫu với hạn mức mô phỏng riêng.");
});
action("simulate", async () => {
  el("simulate").disabled = el("save").disabled = true;
  status("Đang mô phỏng…");
  try { await simulate(); }
  finally {
    if (!previews.has("simulate")) el("simulate").disabled = el("save").disabled = false;
  }
});
async function simulate() {
  const input = el("mode").value === "samples" ? {samples:JSON.parse(el("samples").value)}
    : {from:instant("from"),to:instant("to")};
  const report = await preview("simulate", api(base()+"/policies/simulate",
    {policy:read(),campaignId:selected?.campaignId, ...input}));
  if (!report) return;
  el("summary").textContent = report.evaluated + " giao dịch · " + report.totalRedeemable + " điểm đổi thưởng · "
    + report.totalQualifying + " điểm xét hạng · " + report.missing + " thiếu dữ liệu · "
    + report.affectedMembers + " khách chịu tác động"
    + (report.affectedAmount == null ? "" : " · " + report.affectedAmount + " " + report.currency);
  el("result").textContent = pretty(report);
  status("Đã mô phỏng. Không ghi điểm.");
}
function choose(rule) {
  selected = rule;
  draft = rule ? structuredClone(rule.dslJson) : initial();
  if (rule?.status === "ACTIVE") draft.previousRuleId = rule.ruleId;
  el("start").value = "";
  dirty();
  draw();
  el("submit").disabled = rule?.status !== "DRAFT";
}
function list() {
  el("versions").length = 1;
  for (const rule of rules) el("versions").add(new Option("#" + rule.ruleId + " · " + rule.dslJson.earnSource + " · " + rule.status, rule.ruleId));
}
el("versions").onchange = () => choose(rules.find(r => r.ruleId === Number(el("versions").value)));
let inspections = [], available = [];
const moduleLabel = item => item.id + " · v" + item.version;
function showCatalog(items) {
  clearResults();
  available = items;
  el("comparisons").hidden = items.length < 2;
  el("compareModule").replaceChildren(...items.map(item => new Option(moduleLabel(item), item.digest)));
  el("module").length = 1;
  for (const item of items) el("module").add(new Option(moduleLabel(item), item.digest));
  el("module").value = draft.module?.digest ?? "";
}
el("module").onchange = () => {
  draft.module = available.find(item => item.digest === el("module").value);
  dirty();
};
function selection() {
  return inspections[el("inspection").selectedIndex];
}
function inspectSelection() {
  el("moduleDetail").textContent = selection() ? pretty(selection()) : "";
  el("reason").value = "";
  el("moduleAction").value = "APPROVE";
}
el("inspection").onchange = inspectSelection;
async function inspect() {
  const [items, catalog] = await Promise.all([api(base()+"/modules"), api(base()+"/modules/catalog")]);
  inspections = items;
  showCatalog(catalog);
  el("inspection").replaceChildren(...items.map(item => new Option(moduleLabel(item.package.artifact) + " · " + item.state, item.package.digest)));
  inspectSelection();
  status("Đã tải " + items.length + " hồ sơ module.");
}
action("inspect", inspect);
action("register", async () => {
  await api(base()+"/modules", JSON.parse(el("package").value));
  el("package").value = "";
  await inspect();
});
action("reviewModule", async () => {
  if (!selection()) throw Error("Chọn hồ sơ module.");
  const {artifact, digest} = selection().package;
  await api(base()+"/modules/"+el("moduleAction").value, {id:artifact.id,version:artifact.version,digest,reason:el("reason").value});
  await inspect();
  el("inspection").value = digest;
  inspectSelection();
});
action("load", async () => {
  const [catalog, versions, limits, queue, modules] = await Promise.all([api(base()+"/earn-sources"),api(base()+"/rules"),
    api(base()+"/policies/limit-changes"),api(base()+"/policies/pending"),api(base()+"/modules/catalog")]);
  showCatalog(modules);
  el("limits").hidden = limits.length === 0;
  el("limits").textContent = limits.map(item => "Chính sách #" + item.ruleId + " · Trần mới " + item.newLimit
    + " điểm · " + (item.mandatoryFrom ? "Bắt buộc từ " + new Date(item.mandatoryFrom).toLocaleString("vi-VN")
      : "Áp dụng khi phát hành phiên bản tiếp theo")).join(" / ");
  sources = catalog;
  el("source").replaceChildren(...sources.map(s => new Option(s.earnSourceCode)));
  rules = versions.filter(r => r.dslJson?.dslVersion === 2).sort((a,b) => b.ruleId - a.ruleId);
  list(); choose();
  status("Đã tải " + rules.length + " phiên bản · " + queue.pending + " mục chờ"
    + (queue.warning ? " · Cảnh báo quá ngưỡng, mục cũ nhất đã chờ " + queue.oldestSeconds + " giây." : "."), queue.warning);
});
action("save", async () => {
  const policy = read();
  const source = sources.find(s => s.earnSourceCode === policy.earnSource);
  if (!source) throw Error("Tải phiên bản và chọn một nguồn hợp lệ.");
  const saved = await api(base()+"/rules", {earnSourceId:source.earnSourceId,dslJson:policy,campaignId:selected?.campaignId,
    effectiveFrom:el("start").value ? instant("start") : null});
  rules.unshift(saved);
  list(); el("versions").value = saved.ruleId; choose(saved);
  status("Đã lưu bản nháp #" + saved.ruleId);
});
action("submit", async () => {
  const slot = ["loyalty", base(), selected.ruleId, selected.version].join("/");
  const key = sessionStorage.getItem(slot) || crypto.randomUUID();
  sessionStorage.setItem(slot, key);
  const out = await api("/rules/" + selected.ruleId, {status:"ACTIVE",expectedVersion:selected.version}, "PATCH", key);
  sessionStorage.removeItem(slot);
  el("submit").disabled = true;
  status("Đã gửi hồ sơ #" + out.requestId + " cho người duyệt độc lập.");
});
let upgrade;
function clearUpgrade() {
  previews.delete("previewUpgrade");
  upgrade = null;
  el("sendUpgrade").disabled = true;
  el("impact").textContent = "";
}
function clearDependencies() {
  previews.delete("findFact");
  clearUpgrade();
  el("dependencies").replaceChildren();
  el("replacement").value = el("factSummary").textContent = "";
}
el("factName").oninput = el("factVersion").oninput = clearDependencies;
el("dependencies").onchange = el("replacement").oninput = clearUpgrade;
action("findFact", async () => {
  clearDependencies();
  const name = el("factName").value.trim(), version = el("factVersion").valueAsNumber;
  if (!name || !Number.isInteger(version) || version < 1) throw Error("Nhập tên và phiên bản dữ kiện.");
  const items = await preview("findFact", api(base()+"/policies/dependencies?fact="+encodeURIComponent(name)+"&version="+version));
  if (!items) return;
  for (const item of items) {
    const key = JSON.stringify({ruleId:item.ruleId,version:item.version});
    el("dependencies").add(new Option("#"+item.ruleId+" · v"+item.version+" · "+item.status,key));
  }
  el("factSummary").textContent = items.length + " chính sách phụ thuộc.";
  if (items.length && !el("replacement").value) el("replacement").value = pretty({...items[0].fact,version:version+1});
});
action("previewUpgrade", async () => {
  clearUpgrade();
  const rules = Array.from(el("dependencies").selectedOptions, opt => JSON.parse(opt.value));
  if (!rules.length) throw Error("Chọn ít nhất một chính sách.");
  const plan = await preview("previewUpgrade", api(base()+"/policies/upgrades", {
    rules,previousVersion:el("factVersion").valueAsNumber,replacement:JSON.parse(el("replacement").value)}));
  if (!plan) return;
  upgrade = plan;
  el("impact").textContent = pretty(upgrade);
  el("sendUpgrade").disabled = false;
});
action("sendUpgrade", async () => {
  const plan = upgrade;
  const pending = await api(base()+"/policies/upgrades/"+plan.upgradeId+"/submit", {});
  if (plan === upgrade) el("sendUpgrade").disabled = true;
  status("Đã gửi hồ sơ nâng cấp #" + pending.requestId);
});

async function showRequest() {
  const item = pending.find(p => p.requestId === Number(el("request").value));
  el("approve").disabled = true;
  el("approval").value = el("detail").textContent = "";
  el("flow").disabled = item?.type !== "RULE_ACTIVATION";
  el("flowDetail").textContent = "";
  if (!item) return;
  const detail = item.type === "FACT_UPGRADE" ? await api(base()+"/policies/upgrades/"+item.payload.upgradeId)
    : item.type === "EXPIRY_CHANGE" ? await api(base()+"/expiry-conversions/"+item.requestId)
    : (await api(base()+"/rules")).find(rule => rule.ruleId === item.payload.ruleId);
  if (!detail) throw Error("Không tìm thấy chính sách trong chương trình.");
  if (item.requestId !== Number(el("request").value)) return;
  el("detail").textContent = pretty({requestId:item.requestId,status:item.status,maker:item.requestedBy,requirements:item.requirements,detail});
  el("approve").disabled = !["PENDING","APPLYING"].includes(item.status);
}
el("queueState").onchange = () => {
  pending = [];
  el("request").length = 0;
  showRequest();
};
action("flow", async () => {
  const id = el("request").value;
  const trace = await api(base()+"/workflows/"+id);
  if (id === el("request").value) el("flowDetail").textContent = pretty(trace);
});
el("request").onchange = () => showRequest().catch(error => status(error.message,true));
action("requests", async () => {
  const queue = el("queueState").value;
  const all = await api("/approval-requests?status="+queue);
  if (queue !== el("queueState").value) return;
  pending = all.filter(p => ["RULE_ACTIVATION","FACT_UPGRADE","EXPIRY_CHANGE"].includes(p.type)
    && p.payload?.programId === Number(el("program").value));
  el("request").replaceChildren(...pending.map(p => new Option("#" + p.requestId + " · " + p.type, p.requestId)));
  await showRequest();
  status(pending.length + (queue === "PENDING" ? " hồ sơ chờ duyệt." : " hồ sơ " + queue));
});
action("approve", async () => {
  const ref = el("approval").value.trim();
  if (!ref) throw Error("Nhập mã xác nhận BEP.");
  const result = await api("/approval-requests/" + Number(el("request").value) + "/confirm", {decision:"APPROVED",bepApprovalRef:ref});
  el("approve").disabled = true;
  el("approval").value = "";
  if (result.status !== "PENDING") {
    pending = pending.filter(p => p.requestId !== result.requestId);
    for (const option of Array.from(el("request").options)) {
      if (Number(option.value) === result.requestId) option.remove();
    }
    el("request").selectedIndex = -1;
    el("flow").disabled = true;
    el("flowDetail").textContent = "";
    el("detail").textContent = "";
  }
  status("Trạng thái hồ sơ #" + result.requestId + " · " + result.status);
});
draw();
