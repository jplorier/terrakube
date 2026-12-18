// Workspace favorites (terrakube-io/terrakube#4212): star a workspace from the list, it shows first in a "Starred"
// group, "Starred only" narrows the list, the star survives a reload, the API keeps the owner, refuses a duplicate,
// and unstarring removes the group. Uses the workspaces seed.mjs creates.
// Usage: node favorites.mjs <out dir> <org id> <prefix>
import { start, UI } from "./lib.mjs";

const [out, ORG, prefix] = process.argv.slice(2);
const { browser, page, api, context, token } = await start();
const results = [];
const check = (name, ok, detail = "") => {
  results.push(ok);
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${detail ? ` - ${detail}` : ""}`);
};
const wsByName = async (name) => (await api("GET", `/organization/${ORG}/workspace?filter[workspace]=name==${name}`)).data[0];
const favorites = async (ws) => (await api("GET", `/organization/${ORG}/workspace/${ws.id}/favorite`)).data;
const raw = (method, path, body) =>
  context.request.fetch(`https://terrakube-api.localhost/api/v1${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/vnd.api+json" },
    data: body ? JSON.stringify(body) : undefined,
  });

const payments = await wsByName("payments-api");
const networking = await wsByName("networking");
for (const ws of [payments, networking]) {
  for (const f of await favorites(ws)) await api("DELETE", `/organization/${ORG}/workspace/${ws.id}/favorite/${f.id}`);
}

const listUrl = `${UI}/organizations/${ORG}/workspaces`;
const openList = async () => {
  await page.goto(listUrl);
  await page.getByRole("button", { name: "Star payments-api" }).first().waitFor({ timeout: 30000 });
};
const listText = () => page.locator("main, .ant-layout-content").first().innerText();

await openList();
check("no Starred group before starring", !(await page.getByText("Starred", { exact: true }).isVisible().catch(() => false)));
await page.screenshot({ path: `${out}/${prefix}-1-before.png` });

await page.getByRole("button", { name: "Star payments-api" }).first().click();
await page.getByText("Starred", { exact: true }).first().waitFor({ timeout: 15000 });
await page.waitForTimeout(1000);
const text = await listText();
check("starred workspace is listed first", text.indexOf("payments-api") < text.indexOf("data-warehouse"),
  `payments-api@${text.indexOf("payments-api")} data-warehouse@${text.indexOf("data-warehouse")}`);
const pressed = await page.getByRole("button", { name: "Star payments-api" }).first().getAttribute("aria-pressed");
check("star button shows starred", pressed === "true", `aria-pressed=${pressed}`);
await page.screenshot({ path: `${out}/${prefix}-2-starred-group.png` });

const stored = await favorites(payments);
check("API stores one favorite for the caller", stored.length === 1 && stored[0].attributes.userId === "admin@example.com",
  JSON.stringify(stored.map((f) => f.attributes.userId)));

const spoof = await raw("POST", `/organization/${ORG}/workspace/${networking.id}/favorite`,
  { data: { type: "workspace_favorite", attributes: { userId: "someone@example.com" } } });
const spoofed = await favorites(networking);
check("userId in the request is ignored", spoof.status() === 201 && spoofed[0]?.attributes.userId === "admin@example.com",
  `${spoof.status()} ${JSON.stringify(spoofed.map((f) => f.attributes.userId))}`);
const duplicate = await raw("POST", `/organization/${ORG}/workspace/${networking.id}/favorite`, { data: { type: "workspace_favorite" } });
check("a second star of the same workspace is refused", duplicate.status() === 409, String(duplicate.status()));
await api("DELETE", `/organization/${ORG}/workspace/${networking.id}/favorite/${spoofed[0].id}`);

await openList();
const afterReload = await page.getByRole("button", { name: "Star payments-api" }).first().getAttribute("aria-pressed");
check("star survives a reload", afterReload === "true", `aria-pressed=${afterReload}`);

await page.getByRole("button", { name: "Starred only" }).click();
await page.waitForTimeout(2000);
const onlyText = await listText();
const shown = ["networking", "payments-api", "data-warehouse", "sample-run"].filter((n) => onlyText.includes(n));
check("Starred only shows the starred workspace only", JSON.stringify(shown) === JSON.stringify(["payments-api"]), JSON.stringify(shown));
await page.screenshot({ path: `${out}/${prefix}-3-starred-only.png` });
await page.getByRole("button", { name: "Starred only" }).click();
await page.waitForTimeout(1000);

await page.goto(`${UI}/organizations/${ORG}/workspaces/${payments.id}`);
const header = page.getByRole("button", { name: "Star payments-api" }).first();
await header.waitFor({ timeout: 30000 });
check("workspace header shows the star", (await header.getAttribute("aria-pressed")) === "true");
await page.screenshot({ path: `${out}/${prefix}-4-workspace-header.png` });

await openList();
await page.getByRole("button", { name: "Star payments-api" }).first().click();
await page.waitForTimeout(2000);
check("unstarring removes the Starred group", !(await page.getByText("Starred", { exact: true }).isVisible().catch(() => false)));
check("API has no favorite left", (await favorites(payments)).length === 0);

console.log(`${results.filter(Boolean).length}/${results.length} checks passed`);
await browser.close();
process.exit(results.every(Boolean) ? 0 : 1);
