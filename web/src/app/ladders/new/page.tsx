import type { Metadata } from "next";
import Link from "next/link";

import { LadderForm, type RobotWithVersions } from "@/components/LadderForm";
import { listRobots, listVersionsBatch } from "@/lib/api";
import { errorMessageForCode } from "@/lib/error-codes";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "New private ladder" };

export default async function NewLadderPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  const { user } = await requireUser("/ladders/new");
  const { error } = await searchParams;

  const robots = await listRobots();
  // One batch request instead of one versions request per robot;
  // a robot-service outage now surfaces as an error instead of
  // silently rendering every robot versionless (#163).
  const versionsByRobot = await listVersionsBatch(
    robots.map((robot) => robot.id),
  );
  const withVersions: RobotWithVersions[] = robots.map((robot) => ({
    robot,
    versions: versionsByRobot[robot.id] ?? [],
  }));

  return (
    <div className="stack">
      <p>
        <Link href="/ladders">← My private ladders</Link>
      </p>
      <h1>New private ladder</h1>
      <p className="muted">
        Pick robot versions — your own any version, other people&apos;s only
        where the owner allows it. The ladder runs the chosen number of
        battles per pairing, then stops. Only participants can see it.
      </p>
      <LadderForm
        initialError={errorMessageForCode(error)}
        others={withVersions.filter(({ robot }) => robot.owner_id !== user.id)}
        own={withVersions.filter(({ robot }) => robot.owner_id === user.id)}
        userId={user.id}
      />
    </div>
  );
}
