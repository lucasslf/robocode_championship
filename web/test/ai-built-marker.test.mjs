import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

function source(path) {
  return readFileSync(new URL(path, import.meta.url), "utf8");
}

const marker = source("../src/components/AiBuiltMarker.tsx");
const publicLadder = source("../src/components/PublicLadderView.tsx");
const explorer = source("../src/components/StandingsExplorer.tsx");
const championship = source(
  "../src/components/ChampionshipResultsView.tsx",
);
const robotDetail = source(
  "../src/app/public-ladders/[ladder]/robots/[id]/page.tsx",
);
const battlePage = source("../src/app/battles/[id]/page.tsx");

test("marker is a robot icon with accessible AI-built title/aria", () => {
  assert.match(marker, /aria-label="AI-built"/);
  assert.match(marker, /title="AI-built"/);
  assert.match(marker, /role="img"/);
  assert.match(marker, /<svg/);
  assert.match(marker, /aria-hidden="true"/);
  assert.doesNotMatch(marker, />•</);
  assert.match(marker, /aiBuilt !== true/);
});

test("mega standings tag AI rows, AI/human ladders do not", () => {
  assert.match(publicLadder, /ladder\.ladder === "mega"/);
  assert.match(publicLadder, /<AiBuiltMarker/);
  assert.match(publicLadder, /aiBuilt=\{row\.ai_built\}/);
  // Explorer computes mixed-ness from the unfiltered field.
  assert.match(explorer, /showAiMarkers=\{/);
  assert.match(explorer, /ladder\.ladder === "mega"/);
});

test("private standings and battle rows tag AI robots", () => {
  assert.match(championship, /shouldShowAiMarkers/);
  assert.match(championship, /battle\.robot_1_ai_built/);
  assert.match(championship, /battle\.robot_2_ai_built/);
  assert.match(championship, /marks an AI-built robot/);
});

test("mega opponent rows and mixed battle title tag AI side", () => {
  assert.match(robotDetail, /ladder === "mega"/);
  assert.match(robotDetail, /aiBuilt=\{opponent\.ai_built\}/);
  assert.match(battlePage, /battle\.robot_1_ai_built/);
  assert.match(battlePage, /battle\.robot_2_ai_built/);
  assert.match(battlePage, /shouldShowAiMarkers/);
});
