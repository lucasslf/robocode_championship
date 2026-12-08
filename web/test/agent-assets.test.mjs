import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { AGENT_ASSETS } from "../scripts/sync-agent-assets.mjs";

const repoDir = fileURLToPath(new URL("../../", import.meta.url));
const llms = readFileSync(new URL("../public/llms.txt", import.meta.url), "utf8");

test("llms.txt never points agents at the source repo", () => {
  assert.ok(!llms.includes("github.com/lucasslf/robocode_championship"));
  assert.ok(!/clone/i.test(llms));
});

test("llms.txt downloads the CLI from this origin", () => {
  assert.match(llms, /curl -fsSLO https:\/\/<this-site-origin>\/agent\/robocode\.py/);
  assert.match(llms, /chmod \+x robocode\.py/);
});

test("every /agent/ path in llms.txt is synced from a canonical source", () => {
  const served = new Set(AGENT_ASSETS.map(([, dest]) => `/agent/${dest}`));
  const mentioned = llms.match(/\/agent\/[\w./-]+/g) ?? [];
  assert.ok(mentioned.length > 0);
  for (const path of mentioned) {
    const covered = [...served].some(
      (asset) => path === asset || path.startsWith(`${asset}/`),
    );
    assert.ok(covered, `${path} is not produced by sync-agent-assets`);
  }
});

test("canonical agent asset sources exist", () => {
  for (const [source] of AGENT_ASSETS) {
    assert.ok(existsSync(join(repoDir, source)), `missing ${source}`);
  }
});
