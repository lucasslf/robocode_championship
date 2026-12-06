"use client";

import { useEffect, useMemo, useRef, useState } from "react";

import type { PublicLadder } from "@/lib/api";
import { shouldShowAiMarkers } from "@/lib/ai-marker";
import { matchesStanding } from "@/lib/standings-filter";

import { EmptyState } from "./PageState";
import { PublicLadderView } from "./PublicLadderView";

export function StandingsExplorer({
  ladders,
  currentUserId,
  initialLadder,
  initialQuery = "",
  initialMineOnly = false,
}: {
  ladders: PublicLadder[];
  currentUserId: string | null;
  initialLadder?: string;
  initialQuery?: string;
  initialMineOnly?: boolean;
}) {
  const [activeLadder, setActiveLadder] = useState(
    () =>
      ladders.find((ladder) => ladder.ladder === initialLadder)?.ladder ??
      ladders.find((ladder) => ladder.ladder === "human")?.ladder ??
      ladders[0]?.ladder ??
      "",
  );
  const [query, setQuery] = useState(initialQuery);
  const [mineOnly, setMineOnly] = useState(initialMineOnly && !!currentUserId);

  // Sync ladder/search/filter to the URL so standings views are
  // shareable and survive a trip to a robot page and back (UX 3).
  const firstSync = useRef(true);
  useEffect(() => {
    if (firstSync.current) {
      firstSync.current = false;
      return;
    }
    const params = new URLSearchParams();
    if (activeLadder) params.set("ladder", activeLadder);
    if (query.trim()) params.set("q", query.trim());
    if (mineOnly) params.set("mine", "1");
    const suffix = params.toString();
    const timer = window.setTimeout(() => {
      // replaceState, not router.replace: syncing the URL must
      // not re-fetch standings or disturb the search input.
      window.history.replaceState(null, "", suffix ? `/?${suffix}` : "/");
    }, 300);
    return () => window.clearTimeout(timer);
  }, [activeLadder, query, mineOnly]);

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

  // Matches in other ladders, so a search that misses here can
  // point at where the robot actually is (UX 3).
  const otherMatches = useMemo(() => {
    if (!query.trim()) return [];
    return ladders
      .filter((item) => item.ladder !== activeLadder)
      .map((item) => ({
        ladder: item,
        count: [...item.divisions.main, ...item.divisions.access].filter(
          (row) => matchesStanding(row, query, currentUserId, mineOnly),
        ).length,
      }))
      .filter((entry) => entry.count > 0);
  }, [activeLadder, currentUserId, ladders, mineOnly, query]);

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
      {/* Toggle buttons, not tabs: there is no tabpanel/arrow-key
          pattern here, so don't promise one to AT (UX 3). */}
      <div className="tabs" role="group" aria-label="Public ladders">
        {ladders.map((item) => (
          <button
            aria-pressed={item.ladder === activeLadder}
            className={
              item.ladder === activeLadder ? "tab active" : "tab"
            }
            key={item.ladder}
            onClick={() => setActiveLadder(item.ladder)}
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
        {otherMatches.length > 0
          ? ` Also matching in: ${otherMatches
              .map((entry) => `${entry.ladder.name} (${entry.count})`)
              .join(", ")}.`
          : ""}
      </p>
      {otherMatches.length > 0 ? (
        <div className="row">
          {otherMatches.map((entry) => (
            <button
              className="button secondary"
              key={entry.ladder.ladder}
              onClick={() => setActiveLadder(entry.ladder.ladder)}
              type="button"
            >
              View in {entry.ladder.name}
            </button>
          ))}
        </div>
      ) : null}

      {shown === 0 ? (
        <section className="card">
          <EmptyState title="No robots match.">
            {mineOnly
              ? "You have no robots in this ladder yet, or the search hides them."
              : otherMatches.length > 0
                ? `No match in ${ladder.name} — try the other ladder above.`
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
          showAiMarkers={
            ladder.ladder === "mega" &&
            shouldShowAiMarkers(
              [...ladder.divisions.main, ...ladder.divisions.access].map(
                (row) => row.ai_built,
              ),
            )
          }
        />
      )}
    </div>
  );
}
