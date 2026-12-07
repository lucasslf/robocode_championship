import assert from "node:assert/strict";
import test from "node:test";

import { parseInline, parseMarkdown } from "./markdown.ts";

test("parses headings, emphasis, lists, code", () => {
  const blocks = parseMarkdown(
    "# Title\n\nHello **bold** and `code`.\n\n- one\n- two\n\n```\nx < y\n```",
  );
  assert.equal(blocks[0].type, "heading");
  assert.equal(blocks[1].type, "paragraph");
  assert.deepEqual(blocks[2], {
    type: "list",
    ordered: false,
    items: [
      [{ type: "text", text: "one" }],
      [{ type: "text", text: "two" }],
    ],
  });
  assert.deepEqual(blocks[3], { type: "code", text: "x < y" });
});

test("raw HTML stays inert text", () => {
  const blocks = parseMarkdown('<script>alert(1)</script> <img src=x onerror=alert(1)>');
  assert.equal(blocks[0].type, "paragraph");
  if (blocks[0].type === "paragraph") {
    assert.ok(
      blocks[0].children.every(
        (child) => child.type === "text" && child.text.includes("<"),
      ),
    );
  }
});

test("only http/https/mailto links become links", () => {
  assert.deepEqual(parseInline("[ok](https://example.com)"), [
    {
      type: "link",
      href: "https://example.com",
      children: [{ type: "text", text: "ok" }],
    },
  ]);
  for (const bad of [
    "[x](javascript:alert(1))",
    "[x](data:text/html,hi)",
    "[x](/relative)",
  ]) {
    assert.ok(parseInline(bad).every((child) => child.type !== "link"), bad);
  }
});
