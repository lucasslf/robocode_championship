import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

const nav = readFileSync(
  new URL("../src/components/SiteNav.tsx", import.meta.url),
  "utf8",
);
const css = readFileSync(
  new URL("../src/app/globals.css", import.meta.url),
  "utf8",
);

function orderOf(source, labels) {
  const indexes = labels.map((label) => {
    const index = source.indexOf(label);
    assert.notEqual(index, -1, `missing ${label}`);
    return index;
  });
  assert.deepEqual(
    indexes,
    [...indexes].sort((a, b) => a - b),
    `expected ${labels.join(" before ")}`,
  );
}

test("public menu, then logged-in-only menus, then Help/auth group", () => {
  orderOf(nav, [
    "nav-group-primary",
    '"Standings"',
    '"My robots"',
    '"My ladders"',
    '"Account"',
    '"Admin"',
    "nav-group-utility",
    '"Help"',
  ]);
});

test("Register, Log in, and Log out live in the last utility group", () => {
  const utility = nav.slice(nav.indexOf("nav-group-utility"));
  orderOf(utility, ['"Help"', '"Log in"', '"Register"']);
  assert.ok(utility.includes("Log out"));
  assert.ok(!nav.slice(0, nav.indexOf("nav-group-utility")).includes('"Help"'));
});

test("utility group is separate and right-aligned, stacking on mobile", () => {
  assert.match(css, /\.nav-group-utility \{\n  margin-left: auto;/);
  assert.match(css, /\.nav-group-utility \{[^}]*border-left:/);
  const mobile = css.slice(css.indexOf("@media (max-width: 40rem)"));
  assert.match(mobile, /\.site-nav \{\n    flex-direction: column;/);
  assert.match(mobile, /\.nav-group-utility \{[^}]*border-top:/);
});
