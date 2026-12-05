import Link from "next/link";

import type { PublicLadders, Robot } from "@/lib/api";
import { describeStatus, robotLadderStatuses } from "@/lib/ladder-status";

/**
 * Owner-facing ladder status: division, rank, APS and battle progress
 * per ladder, or why the robot is not competing. `ladders` is null
 * when the championship service could not be reached.
 */
export function RobotLadderStatus({
  robot,
  ladders,
}: {
  robot: Robot;
  ladders: PublicLadders | null;
}) {
  if (!robot.ladder_participation) {
    return (
      <p className="muted">
        Not in the public ladder system (private only). Enable ladder
        participation in Settings to start competing from the access
        division.
      </p>
    );
  }
  if (ladders === null) {
    return (
      <p className="muted">
        Ladder status is temporarily unavailable — the robot is entered
        in the public ladder system.
      </p>
    );
  }
  const statuses = robotLadderStatuses(ladders, robot.id);
  if (statuses.length === 0) {
    return (
      <p className="muted">
        Entered in the public ladder system; it will appear in the access
        division once the scheduler picks it up. Battles are scheduled
        automatically — nothing else to do.
      </p>
    );
  }
  return (
    <ul className="stack">
      {statuses.map((status) => (
        <li key={status.ladder}>
          {describeStatus(status)}{" "}
          <Link
            href={`/public-ladders/${status.ladder}/robots/${robot.id}`}
          >
            Details
          </Link>
        </li>
      ))}
    </ul>
  );
}
