// End-to-end check of the workspace tabs and the workspace-scoping fix against a running Terrakube.
// Usage: node scenario.mjs <screenshot dir> <org id> <prefix>
import { start, UI } from "./lib.mjs";

const [out, ORG, prefix = "tabs"] = process.argv.slice(2);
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
// The tab bar's own nav: pages inside a tab can render tabs too.
const NAV = ".workspace-tabs-bar > .ant-tabs-nav";
const tabs = () => page.locator(`${NAV} [role=tab]`).allInnerTexts();
const activeTab = () => page.locator(`${NAV} .ant-tabs-tab-active [role=tab]`).innerText();
// The outer panel of the tab on screen (pages inside can have their own tabs, which come later in the document).
const pane = () => page.locator(".workspace-tabs-bar [role=tabpanel]:visible").first();
const addTab = () => page.locator(`${NAV} .ant-tabs-nav-add`).first().click();

const wsList = (await api("GET", `/organization/${ORG}/workspace`)).data;
const ws = Object.fromEntries(wsList.map((w) => [w.attributes.name, w.id]));
const listPath = `/organizations/${ORG}/workspaces`;

// Start clean: no tabs left from an earlier run.
await page.evaluate(() => Object.keys(sessionStorage).filter((k) => k.startsWith("terrakube.workspaceTabs.")).forEach((k) => sessionStorage.removeItem(k)));

// 1. The Workspaces section opens with one tab on the list, under the breadcrumb.
await page.goto(UI + listPath);
await settle();
await snap("list");
check("section opens with one tab on the workspace list", JSON.stringify(await tabs()) === '["Workspaces"]', JSON.stringify(await tabs()));
const crumbAboveTabs = await page.evaluate(() => {
  const crumb = document.querySelector(".workspace-tabs-crumbs .ant-breadcrumb");
  const bar = document.querySelector(".workspace-tabs-bar .ant-tabs-nav");
  return Boolean(crumb && bar && crumb.getBoundingClientRect().bottom <= bar.getBoundingClientRect().top + 1);
});
check("breadcrumb sits above the tab bar", crumbAboveTabs);

// 2. Open networking and go to its Variables page in this tab.
await page.getByRole("link", { name: "Open workspace networking" }).click();
await settle();
await page.goto(UI + `${listPath}/${ws.networking}/variables`);
await settle();
check("tab is named after the workspace", (await activeTab()) === "networking", await activeTab());
await snap("networking-variables");

// 3. "+" opens a new tab on the list; open payments-api there.
await addTab();
await settle();
check("new tab opens on the workspace list", page.url().endsWith(listPath) && (await pane().getByText("Workspaces in the").count()) > 0, page.url());
await snap("new-tab-list");
await pane().getByRole("link", { name: "Open workspace payments-api" }).click();
await settle();
check("second tab shows payments-api", (await activeTab()) === "payments-api" && page.url().includes(ws["payments-api"]), page.url());
check("two tabs open", JSON.stringify(await tabs()) === '["networking","payments-api"]', JSON.stringify(await tabs()));
await snap("two-tabs");

// 4. Switching back keeps the first tab's page and puts its URL back.
const networkingPane = page.locator(".workspace-tabs-bar [role=tabpanel]").first();
await networkingPane.evaluate((el) => el.setAttribute("data-probe", "still-mounted"));
await page.locator(`${NAV} [role=tab]`, { hasText: "networking" }).click();
await settle();
check("switching back restores the URL", page.url().endsWith(`${ws.networking}/variables`), page.url());
check(
  "the hidden tab stayed mounted (same DOM node)",
  (await page.locator('[role=tabpanel][data-probe="still-mounted"]').count()) === 1
);
check("document title follows the tab on screen", (await page.title()).startsWith("networking"), await page.title());
await snap("back-to-networking");

// 5. The fix: with payments-api also mounted, a variable added from the networking tab goes to networking.
const key = `${prefix}_region_${Date.now()}`;
const posts = [];
page.on("request", (r) => r.method() === "POST" && r.url().includes("/variable") && posts.push(r.url()));
await pane().getByRole("button", { name: /add variable/i }).click();
await page.locator(".ant-modal #create-org_key").fill(key);
await page.locator(".ant-modal #create-org_value").fill("us-east-1");
await page.getByRole("button", { name: "Save variable" }).click();
await settle();
const varsOf = async (name) =>
  (await api("GET", `/organization/${ORG}/workspace/${ws[name]}/variable`)).data.map((v) => v.attributes.key);
check(
  "variable saved from the networking tab is on networking",
  (await varsOf("networking")).includes(key),
  posts.map((u) => u.replace(/^.*\/organization\//, "organization/")).join(", ")
);
check("and not on payments-api", !(await varsOf("payments-api")).includes(key));
await snap("variable-saved");

// 6. The run dialog in the networking tab loads networking, not the other mounted workspace.
const gets = [];
const onGet = (r) => r.method() === "GET" && /\/workspace\/[0-9a-f-]+$/.test(r.url()) && gets.push(r.url());
page.on("request", onGet);
await page.reload();
await settle();
page.off("request", onGet);
check(
  "after a reload the run dialog of the tab on screen loads its own workspace",
  gets.some((u) => u.endsWith(ws.networking)) && !gets.some((u) => u.endsWith(ws["payments-api"])),
  gets.map((u) => u.split("/").pop()).join(", ")
);

// 7. Tabs come back after a reload, the restored one keeps its name before it is opened.
check("tabs are restored after a reload", JSON.stringify(await tabs()) === '["networking","payments-api"]', JSON.stringify(await tabs()));
await snap("after-reload");

// 8. Closing the tab on screen shows the next one; the last tab cannot be closed.
await page.locator(`${NAV} .ant-tabs-tab-active .ant-tabs-tab-remove`).click();
await settle();
check("closing the tab on screen shows the next tab", (await activeTab()) === "payments-api" && page.url().includes(ws["payments-api"]), page.url());
check("the last tab has no close button", (await page.locator(`${NAV} .ant-tabs-tab-remove`).count()) === 0);
await snap("after-close");

// 9. Leaving the section and coming back with the back button brings the tab back on its page.
await page.goto(UI + `/organizations/${ORG}/registry`);
await settle();
await page.goBack();
await settle();
check(
  "tabs survive a visit to another section",
  JSON.stringify(await tabs()) === '["payments-api"]' && page.url().includes(ws["payments-api"]),
  `${JSON.stringify(await tabs())} ${page.url()}`
);
await snap("back-from-registry");

const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} checks passed`);
await browser.close();
process.exit(failed.length ? 1 : 0);
