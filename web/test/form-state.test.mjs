import assert from "node:assert/strict";
import test from "node:test";

import {
  ladderValues,
  loginValues,
  registerValues,
  resetPasswordValues,
  robotValues,
  settingsValues,
  versionValues,
} from "../src/lib/form-state.ts";

function form(entries) {
  const data = new FormData();
  for (const [name, value] of entries) data.append(name, value);
  return data;
}

test("login preserves username, never the password", () => {
  const values = loginValues(
    form([
      ["username", " lucas "],
      ["password", "secret-password"],
    ]),
  );
  assert.deepEqual(values, { username: "lucas" });
});

test("register preserves username and invite code, not password", () => {
  const values = registerValues(
    form([
      ["username", "lucas"],
      ["password", "secret-password"],
      ["invite_code", " ABC-123 "],
    ]),
  );
  assert.deepEqual(values, { username: "lucas", inviteCode: "ABC-123" });
});

test("robot form preserves choices and jar name only", () => {
  const jar = new File(["jar-bytes"], "Wiggins.jar");
  const values = robotValues(
    form([
      ["file", jar],
      ["name", "Wiggins"],
      ["ai_built", "true"],
      ["private_ladder_allowed", "on"],
    ]),
  );
  assert.deepEqual(values, {
    name: "Wiggins",
    aiBuilt: "true",
    ladderParticipation: false,
    privateLadderAllowed: true,
    fileName: "Wiggins.jar",
  });
});

test("version and settings preserve checkbox choices", () => {
  assert.deepEqual(versionValues(form([["activate", "on"]])), {
    activate: true,
    fileName: undefined,
  });
  assert.deepEqual(
    settingsValues(
      form([
        ["name", "Hippo"],
        ["ladder_participation", "on"],
      ]),
    ),
    { name: "Hippo", ladderParticipation: true, privateLadderAllowed: false },
  );
});

test("ladder preserves name, battles, and every selected entry", () => {
  const values = ladderValues(
    form([
      ["name", "Friday ladder"],
      ["battles_per_pairing", "3"],
      ["entry", "robot-a:version-1"],
      ["entry", "robot-b:version-2"],
    ]),
  );
  assert.deepEqual(values, {
    name: "Friday ladder",
    battlesPerPairing: "3",
    entries: ["robot-a:version-1", "robot-b:version-2"],
  });
});

test("reset preserves the token, never the password", () => {
  const values = resetPasswordValues(
    form([
      ["token", " tok-123 "],
      ["new_password", "secret-password"],
    ]),
  );
  assert.deepEqual(values, { token: "tok-123" });
});
