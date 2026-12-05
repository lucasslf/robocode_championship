import type { Metadata } from "next";
import Link from "next/link";

import { EmptyState } from "@/components/PageState";
import { RobotLadderStatus } from "@/components/RobotLadderStatus";
import { getPublicLadders, listRobots } from "@/lib/api";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "My robots" };

export default async function RobotsPage({
  searchParams,
}: {
  searchParams: Promise<{ deleted?: string }>;
}) {
  const { user } = await requireUser("/robots");
  const [robots, ladders] = await Promise.all([
    listRobots(user.id),
    getPublicLadders().catch(() => null),
  ]);
  const { deleted } = await searchParams;

  return (
    <div className="stack">
      <div className="row">
        <h1>My robots</h1>
        <Link className="button" href="/robots/new">
          New robot
        </Link>
      </div>
      {deleted ? <p className="alert success" role="status">Robot deleted.</p> : null}
      {robots.length === 0 ? (
        <section className="card">
          <EmptyState
            actionHref="/robots/new"
            actionLabel="Upload your first robot"
            title="No robots yet."
          >
            Upload a jar to create your first robot and enter the ladders.
          </EmptyState>
        </section>
      ) : (
        <div className="grid">
          {robots.map((robot) => (
            <article className="card" key={robot.id}>
              <h2>
                <Link href={`/robots/${robot.id}`}>{robot.name}</Link>
              </h2>
              <p>
                <span className="badge">
                  {robot.ai_built ? "AI-built" : "Human-built"}
                </span>{" "}
                <span className="badge">
                  {robot.ladder_participation
                    ? "In ladder system"
                    : "Private only"}
                </span>
              </p>
              <p className="muted">
                Active version:{" "}
                {robot.active_version?.version_label ?? "none"}
              </p>
              <RobotLadderStatus ladders={ladders} robot={robot} />
            </article>
          ))}
        </div>
      )}
    </div>
  );
}
