// Every workspace operation inside the workspace tabs, with another workspace open (and running) in a hidden tab.
// Usage: node ops.mjs <screenshot dir> <org id> <prefix>
// Needs the workspaces "sample-run" (git-backed, runnable) and "networking" in the organization.
import { start, UI } from "./lib.mjs";

const [out, ORG, prefix = "ops"] = process.argv.slice(2);
const { browser, page, api } = await start();
const results = [];
const check = (name, ok, detail = "") => {
  results.push({ name, ok, detail });
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${detail ? ` (${detail})` : ""}`);
};
let shot = 0;
const snap = async (name) => page.screenshot({ path: `${out}/${prefix}-${String(++shot).padStart(2, "0")}-${name}.png` });
const settle = async () => {
  await page.waitForLoadState("networkidle");
  await page.waitForTimeout(1200);
};
const NAV = ".workspace-tabs-bar > .ant-tabs-nav";
const pane = () => page.locator(".workspace-tabs-bar > div > div > [role=tabpanel]:visible").first();
const activeTab = () => page.locator(`${NAV} .ant-tabs-tab-active [role=tab]`).innerText();
const showTab = (name) => page.locator(`${NAV} [role=tab]`, { hasText: name }).click();
const sidebar = (name) => page.locator(".app-sidebar").getByRole("link", { name, exact: true }).click();
const pageErrors = [];
page.on("pageerror", (e) => pageErrors.push(e.message));
const consoleErrors = [];
page.on("console", (m) => m.type() === "error" && !/same key|Failed to load resource|Warning: \[antd:/.test(m.text()) && consoleErrors.push(m.text().slice(0, 200)));
const failedRequests = [];
page.on("response", (r) => r.status() >= 400 && failedRequests.push(`${r.status()} ${r.request().method()} ${r.url().replace(/^https:\/\/[^/]+/, "")}`));

const wsList = (await api("GET", `/organization/${ORG}/workspace`)).data;
const ws = Object.fromEntries(wsList.map((w) => [w.attributes.name, w]));
const A = ws["sample-run"].id;
const B = ws.networking.id;
const wsAttr = async (id) => (await api("GET", `/organization/${ORG}/workspace/${id}`)).data.attributes;
const count = async (id, kind) => (await api("GET", `/organization/${ORG}/workspace/${id}/${kind}`)).data.length;

// Clean start: both unlocked, no tabs left from earlier runs.
for (const id of [A, B]) {
  if ((await wsAttr(id)).locked) {
    await api("PATCH", `/organization/${ORG}/workspace/${id}`, { data: { type: "workspace", id, attributes: { locked: false } } });
  }
}
await page.evaluate(() => Object.keys(sessionStorage).filter((k) => k.startsWith("terrakube.workspaceTabs.")).forEach((k) => sessionStorage.removeItem(k)));
const descriptionA = (await wsAttr(A)).description;
const schedulesBefore = { A: await count(A, "schedule"), B: await count(B, "schedule") };

// A new sleep length replaces time_sleep, so the run below always has something to apply (~1 minute).
const durationVar = (await api("GET", `/organization/${ORG}/workspace/${A}/variable`)).data.find((v) => v.attributes.key === "create_duration");
if (durationVar) {
  await api("PATCH", `/organization/${ORG}/workspace/${A}/variable/${durationVar.id}`, {
    data: { type: "variable", id: durationVar.id, attributes: { value: `${40 + Math.floor(Math.random() * 20)}s` } },
  });
}

// 1. Tab A: start a "Plan and apply" run on sample-run.
await page.goto(`${UI}/organizations/${ORG}/workspaces`);
await settle();
await page.getByRole("link", { name: "Open workspace sample-run" }).click();
await settle();
await pane().getByRole("button", { name: /run now/i }).click();
const planAndApply = page.locator(".ant-modal label", { hasText: "Plan and apply" });
await planAndApply.waitFor();
await page.waitForTimeout(800); // the dialog finishes loading templates and branches
await planAndApply.click();
await page.getByRole("button", { name: "Start run" }).click();
await page.waitForURL(/\/runs\/[^/]+$/, { timeout: 30000 });
await settle();
const jobId = page.url().match(/\/runs\/([^/?]+)/)?.[1];
check("run started from tab A opens its run page", Boolean(jobId) && page.url().includes(A), page.url().replace(UI, ""));
const runPath = page.url().replace(UI, "");
await snap("run-started");

// 2. Tab B: networking, while the run goes on in the hidden tab.
await page.locator(`${NAV} .ant-tabs-nav-add`).first().click();
await settle();
await pane().getByRole("link", { name: "Open workspace networking" }).click();
await settle();
const paneA = page.locator(".workspace-tabs-bar > div > div > [role=tabpanel]").first();
await paneA.evaluate((el) => el.setAttribute("data-probe", "tab-a"));
const jobStatusDuringB = (await api("GET", `/organization/${ORG}/job/${jobId}`)).data.attributes.status;
check("tab B opens while tab A's run is in progress", (await activeTab()) === "networking", `job status: ${jobStatusDuringB}`);
await snap("tab-b-while-running");

// 3. Every workspace page in tab B.
const pages = [
  ["Overview", ""],
  ["Runs", "/runs"],
  ["States", "/states"],
  ["Variables", "/variables"],
  ["Schedules", "/schedules"],
  ["Run triggers", "/run-triggers"],
  ["Settings", "/settings/general"],
];
const healthy = async () =>
  (await pane().getByText(/Something went wrong|unexpected error|does not exist or has moved/i).count()) === 0;
for (const [label, suffix] of pages) {
  await sidebar(label);
  await settle();
  const ok = page.url().endsWith(`${B}${suffix}`) && (await activeTab()) === "networking" && (await healthy());
  check(`tab B: ${label} page loads for networking`, ok, page.url().replace(UI, ""));
  await snap(`b-${label.toLowerCase().replace(/\s+/g, "-")}`);
}

// 4. Every settings section in tab B (the settings menu replaces the workspace menu in the sidebar).
const sections = [
  ["General", "general"],
  ["Policies", "policies"],
  ["Locking", "locking"],
  ["SSH key", "sshkey"],
  ["Webhook", "webhook"],
  ["Notifications", "notifications"],
  ["State shared", "state-shared"],
  ["Team access", "team-access"],
  ["Destruction and deletion", "advanced"],
];
for (const [label, slug] of sections) {
  await sidebar(label);
  await settle();
  const ok = page.url().endsWith(`${B}/settings/${slug}`) && (await healthy());
  check(`tab B: settings ${label} loads`, ok, page.url().replace(UI, ""));
  await snap(`b-settings-${slug}`);
}

// 5. Changes from tab B land on networking, not on the workspace in tab A.
await sidebar("General");
await settle();
const description = `edited from the networking tab ${Date.now() % 100000}`;
await pane().locator("#form-settings_description").fill(description);
await pane().getByRole("button", { name: "Save settings" }).click();
await settle();
check(
  "settings saved in tab B change networking only",
  (await wsAttr(B)).description === description && (await wsAttr(A)).description === descriptionA,
  description
);
await snap("b-settings-saved");

await page.locator(".app-sidebar").getByRole("menuitem", { name: /Back to workspace/ }).click();
await settle();
await pane().getByRole("button", { name: /(^|\s)Lock$/ }).click();
await settle();
check("Lock in tab B locks networking only", (await wsAttr(B)).locked === true && (await wsAttr(A)).locked === false);
await snap("b-locked");
await pane().getByRole("button", { name: /(^|\s)Unlock$/ }).click();
await page.getByRole("button", { name: "Unlock workspace" }).click(); // "Unlock networking?" confirmation
await settle();
check("Unlock in tab B unlocks networking", (await wsAttr(B)).locked === false);

await sidebar("Schedules");
await settle();
await pane().getByRole("button", { name: "Add schedule" }).click();
await page.locator(".ant-modal #create-org_templateId").click();
await page.locator(".ant-select-dropdown:visible .ant-select-item-option", { hasText: /^Plan$/ }).click();
await page.getByRole("button", { name: "Save schedule" }).click();
await settle();
check(
  "schedule added in tab B is on networking only",
  (await count(B, "schedule")) === schedulesBefore.B + 1 && (await count(A, "schedule")) === schedulesBefore.A,
  `networking ${schedulesBefore.B} -> ${await count(B, "schedule")}, sample-run ${await count(A, "schedule")}`
);
await snap("b-schedule-added");

await sidebar("Variables");
await settle();
const key = `ops_${Date.now() % 100000}`;
await pane().getByRole("button", { name: /add variable/i }).click();
await page.locator(".ant-modal #create-org_key").fill(key);
await page.locator(".ant-modal #create-org_value").fill("from-tab-b");
await page.getByRole("button", { name: "Save variable" }).click();
await settle();
const varKeys = async (id) => (await api("GET", `/organization/${ORG}/workspace/${id}/variable`)).data.map((v) => v.attributes.key);
check("variable added in tab B is on networking only", (await varKeys(B)).includes(key) && !(await varKeys(A)).includes(key), key);

// 6. Back to tab A: same DOM, same run page, and the run finished while the tab was hidden.
let status = "";
for (let i = 0; i < 60; i++) {
  status = (await api("GET", `/organization/${ORG}/job/${jobId}`)).data.attributes.status;
  if (["completed", "failed", "rejected", "cancelled", "noChanges"].includes(status)) break;
  await page.waitForTimeout(5000);
}
check("the run in tab A finished while tab B was on screen", status === "completed", `job status: ${status}`);
await showTab("sample-run");
await settle();
check("tab A kept its page mounted", (await page.locator('[data-probe="tab-a"]').count()) === 1);
check("tab A is back on its run page", page.url().endsWith(runPath), page.url().replace(UI, ""));
await page.waitForTimeout(12000); // one polling interval
const runShowsDone = (await pane().getByText(/completed/i).count()) > 0;
check("tab A shows the finished run without a reload", runShowsDone);
await snap("a-run-finished");

await sidebar("States");
await settle();
const stateRows = await pane().getByText(/Run #\d+/).count();
check("tab A: States lists the state the run wrote", stateRows > 0, `${stateRows} entries`);
await snap("a-states");
await sidebar("Overview");
await settle();
const resources = (await wsAttr(A)).resourceCount ?? null;
check("tab A: Overview loads after the run", await healthy(), `resourceCount ${resources}`);
await snap("a-overview");

check("no uncaught page errors", pageErrors.length === 0, pageErrors.slice(0, 3).join(" | "));
check("no console errors (other than the breadcrumb key warning, #4157)", consoleErrors.length === 0, consoleErrors.slice(0, 3).join(" | "));
console.log("HTTP errors seen by the page:\n  " + ([...new Set(failedRequests)].join("\n  ") || "none"));

// The schedule added above would run a plan on networking every minute.
for (const schedule of (await api("GET", `/organization/${ORG}/workspace/${B}/schedule`)).data) {
  await api("DELETE", `/organization/${ORG}/workspace/${B}/schedule/${schedule.id}`);
}

const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
await browser.close();
process.exit(failed.length ? 1 : 0);
