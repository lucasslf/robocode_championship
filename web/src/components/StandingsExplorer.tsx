"use client";

import { useMemo, useState } from "react";

import type { PublicLadder } from "@/lib/api";
import { matchesStanding } from "@/lib/standings-filter";

import { EmptyState } from "./PageState";
import { PublicLadderView } from "./PublicLadderView";

export function StandingsExplorer({
  ladders,
  currentUserId,
}: {
  ladders: PublicLadder[];
  currentUserId: string | null;
}) {
  const [activeLadder, setActiveLadder] = useState(
    () =>
      ladders.find((ladder) => ladder.ladder === "human")?.ladder ??
      ladders[0]?.ladder ??
      "",
  );
  const [query, setQuery] = useState("");
  const [mineOnly, setMineOnly] = useState(false);

  const ladder = ladders.find((item) => item.ladder === activeLadder);
  const filtered = useMemo(() => {
    if (!ladder) {
      return null;
    }
    return {
      ...ladder,
      divisions: {
        main: ladder.divisions.main.filter((row) =>
          matchesStanding(row, query, currentUserId, mineOnly),
        ),
        access: ladder.divisions.access.filter((row) =>
          matchesStanding(row, query, currentUserId, mineOnly),
        ),
      },
    };
  }, [currentUserId, ladder, mineOnly, query]);

  if (!ladder || !filtered) {
    return (
      <EmptyState
        title="No public ladders yet."
        actionHref="/help"
        actionLabel="How ladders work"
      >
        Standings appear here once robots join a public ladder.
      </EmptyState>
    );
  }

  const total =
    ladder.divisions.main.length + ladder.divisions.access.length;
  const shown =
    filtered.divisions.main.length + filtered.divisions.access.length;
  const filtering = query.trim() !== "" || mineOnly;

  return (
    <div className="stack">
      <div className="tabs" role="tablist" aria-label="Public ladders">
        {ladders.map((item) => (
          <button
            aria-selected={item.ladder === activeLadder}
            className={
              item.ladder === activeLadder ? "tab active" : "tab"
            }
            key={item.ladder}
            onClick={() => setActiveLadder(item.ladder)}
            role="tab"
            type="button"
          >
            {item.name}
          </button>
        ))}
      </div>

      <div className="standings-controls">
        <label>
          Search robots or owners
          <input
            onChange={(event) => setQuery(event.target.value)}
            placeholder="Robot, version, or owner"
            type="search"
            value={query}
          />
        </label>
        {currentUserId ? (
          <label className="checkbox">
            <input
              checked={mineOnly}
              onChange={(event) => setMineOnly(event.target.checked)}
              type="checkbox"
            />
            My robots only
          </label>
        ) : null}
      </div>

      <p aria-live="polite" className="muted">
        Showing {shown} of {total} robots in {ladder.name}.
      </p>

      {shown === 0 ? (
        <section className="card">
          <EmptyState title="No robots match.">
            {mineOnly
              ? "You have no robots in this ladder yet, or the search hides them."
              : "Try a different robot, version, or owner search."}
          </EmptyState>
          {filtering ? (
            <button
              className="button secondary"
              onClick={() => {
                setQuery("");
                setMineOnly(false);
              }}
              type="button"
            >
              Clear search and filters
            </button>
          ) : null}
        </section>
      ) : (
        <PublicLadderView
          currentUserId={currentUserId}
          ladder={filtered}
        />
      )}
    </div>
  );
}
