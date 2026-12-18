// Structured plan view, long multi-line string change (terrakube-io/terrakube#4211): applies the fork's
// pr-assets/structured-full-value/example with image_tag 1.27.0, plans 1.27.1, then opens the run's structured
// view, screenshots the clipped row, opens "Show full change" and checks the line diff.
// Usage: node structured-full-value.mjs <out dir> <org id> <prefix>
import { start, UI } from "./lib.mjs";

const [out, ORG, prefix] = process.argv.slice(2);
const { browser, page, api } = await start();
const results = [];
const check = (name, ok, detail = "") => {
  results.push(ok);
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${detail ? ` - ${detail}` : ""}`);
};

const WS = "chart-values";
let ws = (await api("GET", `/organization/${ORG}/workspace?filter[workspace]=name==${WS}`)).data[0];
if (!ws) {
  ws = (await api("POST", `/organization/${ORG}/workspace`, {
    data: { type: "workspace", attributes: {
      name: WS, description: "long multi-line string", iacType: "terraform", terraformVersion: "1.9.8", executionMode: "remote",
      source: "https://github.com/jplorier/terrakube.git", branch: "pr-assets", folder: "/structured-full-value/example",
    } },
  })).data;
}

const setTag = async (value) => {
  const vars = (await api("GET", `/organization/${ORG}/workspace/${ws.id}/variable`)).data;
  const existing = vars.find((v) => v.attributes.key === "image_tag");
  const attributes = { key: "image_tag", value, category: "TERRAFORM", sensitive: false, hcl: false };
  if (existing) {
    await api("PATCH", `/organization/${ORG}/workspace/${ws.id}/variable/${existing.id}`, { data: { type: "variable", id: existing.id, attributes } });
  } else {
    await api("POST", `/organization/${ORG}/workspace/${ws.id}/variable`, { data: { type: "variable", attributes } });
  }
};

const runJob = async (templateName) => {
  const template = (await api("GET", `/organization/${ORG}/template`)).data.find((t) => t.attributes.name === templateName);
  const job = (await api("POST", `/organization/${ORG}/job`, {
    data: { type: "job", attributes: { templateReference: template.id }, relationships: { workspace: { data: { type: "workspace", id: ws.id } } } },
  })).data;
  let status = "";
  for (let i = 0; i < 90; i++) {
    status = (await api("GET", `/organization/${ORG}/job/${job.id}`)).data.attributes.status;
    if (["completed", "failed", "rejected", "cancelled", "noChanges"].includes(status)) break;
    await new Promise((r) => setTimeout(r, 5000));
  }
  console.log(`job ${templateName} ${status}`);
  return { id: job.id, status };
};

// PLAN_JOB=<id> reuses an earlier plan (screenshots only).
let planned = { id: process.env.PLAN_JOB };
if (!planned.id) {
  await setTag("1.27.0");
  const applied = await runJob("Plan and apply");
  check("apply with image_tag 1.27.0", applied.status === "completed", applied.status);

  await setTag("1.27.1");
  planned = await runJob("Plan");
  check("plan with image_tag 1.27.1", ["completed", "noChanges"].includes(planned.status), planned.status);
}

await page.goto(`${UI}/organizations/${ORG}/workspaces/${ws.id}/runs/${planned.id}`);
await page.waitForTimeout(2000);
const planStep = page.locator('[aria-expanded="false"]', { hasText: "Plan" }).first();
await planStep.waitFor({ timeout: 30000 });
await planStep.click();
const row = page.getByRole("button", { name: /terraform_data\.chart_values/ }).first();
await row.waitFor({ timeout: 30000 });
await row.click();
const valueRow = page.locator(".structured-plan-diffRow", { hasText: "nameOverride" }).first();
await valueRow.waitFor();
const tokens = await valueRow.locator(".structured-plan-valueToken").evaluateAll((els) =>
  els.map((el) => ({ clipped: el.scrollWidth > el.clientWidth, width: el.clientWidth }))
);
check("both sides are clipped to one line", tokens.length === 2 && tokens.every((t) => t.clipped), JSON.stringify(tokens));
await valueRow.scrollIntoViewIfNeeded();
await valueRow.screenshot({ path: `${out}/${prefix}-1-clipped.png` });

await valueRow.getByRole("button", { name: "Show full change" }).click();
const lines = await valueRow.locator(".structured-plan-fullValueLine").evaluateAll((els) =>
  els.map((el) => [el.className.replace(/.*--/, ""), el.textContent])
);
const changed = lines.filter(([kind]) => kind !== "unchanged");
check("line diff marks only the tag line", JSON.stringify(changed) === JSON.stringify([
  ["removed", '-   tag: "1.27.0"'],
  ["added", '+   tag: "1.27.1"'],
]), JSON.stringify(changed));
check("line diff shows the whole value", lines.length >= 30, `${lines.length} lines`);
const box = await valueRow.locator(".structured-plan-fullValueContent").evaluate((el) => ({
  maxHeight: getComputedStyle(el).maxHeight, overflowY: getComputedStyle(el).overflowY,
}));
check("full change box scrolls instead of growing past 400px", box.maxHeight === "400px" && box.overflowY === "auto", JSON.stringify(box));
await page.waitForTimeout(500);
await valueRow.screenshot({ path: `${out}/${prefix}-2-full-change.png` });

await valueRow.getByRole("button", { name: "Hide full change" }).click();
check("hide collapses it again", (await valueRow.locator(".structured-plan-fullValueContent").count()) === 0);

await page.screenshot({ path: `${out}/${prefix}-3-page.png`, fullPage: true });
console.log(`${results.filter(Boolean).length}/${results.length} checks passed`);
await browser.close();
process.exit(results.every(Boolean) ? 0 : 1);

