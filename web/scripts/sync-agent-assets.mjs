// Copy the canonical agent CLI/docs/template into web/public/agent/
// at build time, so the site serves them from its own origin and
// llms.txt never has to point agents at the source repo. The
// copies are generated (gitignored); edit cli/, docs/, templates/.
import { cpSync, mkdirSync, rmSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const webDir = join(dirname(fileURLToPath(import.meta.url)), "..");
const repoDir = join(webDir, "..");
const outDir = join(webDir, "public", "agent");

// [canonical source (repo-relative), served path under /agent/]
export const AGENT_ASSETS = [
  ["cli/robocode.py", "robocode.py"],
  ["docs/agents.md", "docs/agents.md"],
  ["docs/agentic-cli.md", "docs/agentic-cli.md"],
  ["docs/phase-1.5-agentic.md", "docs/phase-1.5-agentic.md"],
  ["docs/agent-skill/SKILL.md", "docs/agent-skill/SKILL.md"],
  ["templates/robot", "template/robot"],
];

export function syncAgentAssets() {
  rmSync(outDir, { recursive: true, force: true });
  for (const [source, dest] of AGENT_ASSETS) {
    const target = join(outDir, dest);
    mkdirSync(dirname(target), { recursive: true });
    cpSync(join(repoDir, source), target, { recursive: true });
  }
  return AGENT_ASSETS.map(([, dest]) => `/agent/${dest}`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  for (const path of syncAgentAssets()) console.log(`agent asset ${path}`);
}
