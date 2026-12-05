import assert from "node:assert/strict";
import test from "node:test";

import { chunkIds, collectPages } from "./pagination.ts";

test("collectPages walks limit/offset until a short page", async () => {
  const all = Array.from({ length: 5 }, (_, i) => ({ id: `r${i}` }));
  const calls: Array<[number, number]> = [];
  const rows = await collectPages(async (limit, offset) => {
    calls.push([limit, offset]);
    return all.slice(offset, offset + limit);
  }, 2);
  assert.deepEqual(rows, all);
  assert.deepEqual(calls, [
    [2, 0],
    [2, 2],
    [2, 4],
  ]);
});

test("collectPages handles an exact page multiple and dedupes", async () => {
  const pages = [
    [{ id: "a" }, { id: "b" }],
    [{ id: "b" }, { id: "c" }],
    [],
  ];
  const rows = await collectPages(
    async (_limit, offset) => pages[offset / 2] ?? [],
    2,
  );
  assert.deepEqual(
    rows.map((row) => row.id),
    ["a", "b", "c"],
  );
});

test("collectPages fails instead of looping on endless full pages", async () => {
  await assert.rejects(
    collectPages(async () => [{ id: "x" }, { id: "y" }], 2),
    /pagination bound/,
  );
});

test("chunkIds splits at the batch bound", () => {
  assert.deepEqual(chunkIds([], 2), []);
  assert.deepEqual(chunkIds(["a", "b", "c", "d", "e"], 2), [
    ["a", "b"],
    ["c", "d"],
    ["e"],
  ]);
});
