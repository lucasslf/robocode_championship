import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import test from "node:test";

// Lightweight e2e smoke harness (#253). Playwright in CI would
// need a browser download + seeded backend stack; instead this
// suite (a) pins the main-flow routes/components so a refactor
// cannot silently drop login -> upload -> ladder -> replay, and
// (b) when SMOKE_BASE_URL is set, fetches the public pages of a
// running deployment and asserts they render. See docs/qa-smoke.md.

const appDir = new URL("../src/app/", import.meta.url);

function pageSource(route) {
  const path = new URL(`${route}/page.tsx`, appDir);
  assert.ok(existsSync(path), `missing route src/app/${route}/page.tsx`);
  return readFileSync(path, "utf8");
}

test("main flow routes exist: login, register, upload, ladder, replay", () => {
  pageSource("login");
  pageSource("register");
  pageSource("robots/new"); // jar upload
  pageSource("robots");
  pageSource("public-ladders/[ladder]/robots/[id]");
  pageSource("battles/[id]"); // replay / visualizer
  pageSource("ladders/new");
  pageSource("account");
});

test("home links into the main flows", () => {
  const home = readFileSync(new URL("page.tsx", appDir), "utf8");
  for (const href of ["/robots", "/register", "/login"]) {
    assert.ok(home.includes(`href="${href}"`), `home missing ${href}`);
  }
});

test("replay page renders the battle visualizer", () => {
  const replay = pageSource("battles/[id]");
  assert.match(replay, /BattleVisualizer|visualizer/i);
});

test("upload page renders a robot form", () => {
  const upload = pageSource("robots/new");
  assert.match(upload, /RobotForm|form/i);
});

const baseUrl = process.env.SMOKE_BASE_URL;
test(
  "live smoke: public pages render",
  { skip: !baseUrl && "SMOKE_BASE_URL not set" },
  async () => {
    for (const path of ["/", "/login", "/register", "/help"]) {
      const response = await fetch(new URL(path, baseUrl), {
        redirect: "manual",
      });
      assert.ok(
        response.status < 400,
        `${path} returned ${response.status}`,
      );
      const body = await response.text();
      assert.match(body, /<html/i, `${path} did not render HTML`);
    }
  },
);
