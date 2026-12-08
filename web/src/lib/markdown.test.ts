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

test("mixed inline constructs in one paragraph all parse", () => {
  assert.deepEqual(
    parseInline("Hello **bold** and `code`, *em*, _em2_, [ok](https://example.com)."),
    [
      { type: "text", text: "Hello " },
      { type: "strong", children: [{ type: "text", text: "bold" }] },
      { type: "text", text: " and " },
      { type: "code", text: "code" },
      { type: "text", text: ", " },
      { type: "em", children: [{ type: "text", text: "em" }] },
      { type: "text", text: ", " },
      { type: "em", children: [{ type: "text", text: "em2" }] },
      { type: "text", text: ", " },
      {
        type: "link",
        href: "https://example.com",
        children: [{ type: "text", text: "ok" }],
      },
      { type: "text", text: "." },
    ],
  );
  // Nesting: emphasis inside strong, strong inside a link label.
  assert.deepEqual(parseInline("**bold _em_**"), [
    {
      type: "strong",
      children: [
        { type: "text", text: "bold " },
        { type: "em", children: [{ type: "text", text: "em" }] },
      ],
    },
  ]);
  assert.deepEqual(parseInline("[**bold**](https://example.com)"), [
    {
      type: "link",
      href: "https://example.com",
      children: [
        { type: "strong", children: [{ type: "text", text: "bold" }] },
      ],
    },
  ]);
});

test("unclosed delimiters and code content stay inert", () => {
  assert.deepEqual(parseInline("[abc **bold `code"), [
    { type: "text", text: "[abc **bold `code" },
  ]);
  assert.deepEqual(parseInline("`**not bold** <b>`"), [
    { type: "code", text: "**not bold** <b>" },
  ]);
  // No image construct: `!` is text and the bracket part is a plain link.
  assert.deepEqual(parseInline("![alt](https://example.com/x.png)"), [
    { type: "text", text: "!" },
    {
      type: "link",
      href: "https://example.com/x.png",
      children: [{ type: "text", text: "alt" }],
    },
  ]);
  // Unsafe target is dropped; the label survives as text.
  const unsafe = parseInline("[x](javascript:alert(1))");
  assert.equal(
    unsafe.map((child) => (child.type === "text" ? child.text : "")).join(""),
    "x)",
  );
});

test("adversarial unclosed-delimiter input parses in linear time", () => {
  // Regression test for GHSA-m6x2-mr5c-v6pg: at the 20,000-char author
  // markdown cap these inputs took minutes with the old regex parser
  // (cubic on `[` runs, ~86 s for `[a](` runs) during SSR.
  const inputs = [
    "[".repeat(20000),
    "[a](".repeat(5000),
    "[".repeat(19999) + "]",
    "*a".repeat(10000),
    "_a".repeat(10000),
  ];
  parseInline("warm up **the** `parser` [x](https://example.com)");
  for (const input of inputs) {
    const started = performance.now();
    const nodes = parseInline(input);
    const elapsedMs = performance.now() - started;
    assert.ok(
      elapsedMs < 200,
      `parsing ${input.length} chars took ${elapsedMs.toFixed(1)}ms`,
    );
    assert.ok(nodes.length > 0);
  }
  // The two reported patterns are entirely literal text.
  for (const input of inputs.slice(0, 2)) {
    assert.deepEqual(parseInline(input), [{ type: "text", text: input }]);
  }
});
