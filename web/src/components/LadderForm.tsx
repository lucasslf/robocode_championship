"use client";

import { useActionState, useMemo, useState } from "react";

import { createPrivateLadderAction } from "@/app/actions";
import type { Robot, RobotVersion } from "@/lib/api";
import type { LadderFormState } from "@/lib/form-state";

import { FormError } from "./FormError";
import { HelpTip } from "./HelpTip";
import { SubmitButton } from "./SubmitButton";

export type RobotWithVersions = { robot: Robot; versions: RobotVersion[] };

function ownerLabel(robot: Robot): string | null {
  return robot.owner_username ?? robot.author_name ?? null;
}

function Picker({
  items,
  heading,
  userId,
  selected,
  onToggle,
  query,
}: {
  items: RobotWithVersions[];
  heading: string;
  userId: string;
  selected: Set<string>;
  onToggle: (value: string, checked: boolean) => void;
  query: string;
}) {
  const needle = query.trim().toLowerCase();
  const visible = items.filter(({ robot }) => {
    if (!needle) return true;
    const haystack = [robot.name, ownerLabel(robot)]
      .filter(Boolean)
      .join(" ")
      .toLowerCase();
    return haystack.includes(needle);
  });
  const allowedItems = visible.filter(
    ({ robot }) => robot.owner_id === userId || robot.private_ladder_allowed,
  );
  const notAllowed = visible.filter(
    ({ robot }) => robot.owner_id !== userId && !robot.private_ladder_allowed,
  );
  const renderItem = ({ robot, versions }: RobotWithVersions) => {
    const owner = ownerLabel(robot);
    return (
      <div className="card" key={robot.id}>
        <strong>{robot.name}</strong>{" "}
        <span className="badge">
          {robot.ai_built ? "AI-built" : "Human-built"}
        </span>
        {owner ? <span className="muted"> by {owner}</span> : null}
        {versions.length === 0 ? (
          <p className="muted">No versions.</p>
        ) : (
          versions.map((version) => {
            const value = `${robot.id}:${version.id}`;
            return (
              <label className="checkbox" key={version.id}>
                <input
                  checked={selected.has(value)}
                  name="entry"
                  onChange={(event) => onToggle(value, event.target.checked)}
                  type="checkbox"
                  value={value}
                />{" "}
                {version.version_label ?? version.id.slice(0, 8)}
                {version.is_active ? " (active)" : ""}
              </label>
            );
          })
        )}
      </div>
    );
  };
  return (
    <fieldset className="stack">
      <legend>{heading}</legend>
      {visible.length === 0 ? (
        <p className="muted">
          {items.length === 0
            ? "None yet."
            : "No robots match the filter."}
        </p>
      ) : (
        <>
          {allowedItems.map(renderItem)}
          {notAllowed.length > 0 ? (
            <details>
              <summary>
                {notAllowed.length} robot{notAllowed.length === 1 ? "" : "s"}{" "}
                whose owners do not allow private ladders
              </summary>
              {notAllowed.map(({ robot }) => (
                <p className="muted" key={robot.id}>
                  {robot.name}
                  {ownerLabel(robot) ? ` by ${ownerLabel(robot)}` : ""} —
                  owner does not allow private ladder participation.
                </p>
              ))}
            </details>
          ) : null}
        </>
      )}
    </fieldset>
  );
}

export function LadderForm({
  initialError,
  own,
  others,
  userId,
}: {
  initialError?: string;
  own: RobotWithVersions[];
  others: RobotWithVersions[];
  userId: string;
}) {
  const [state, formAction, pending] = useActionState<LadderFormState, FormData>(
    createPrivateLadderAction,
    { error: initialError },
  );
  const [selected, setSelected] = useState<Set<string>>(
    () => new Set(state.entries ?? []),
  );
  const [query, setQuery] = useState("");
  const [battlesPerPairing, setBattlesPerPairing] = useState(
    state.battlesPerPairing ?? "1",
  );
  const summary = useMemo(() => {
    const count = selected.size;
    const perPairing = Math.min(
      10,
      Math.max(1, Number(battlesPerPairing) || 1),
    );
    const pairings = (count * (count - 1)) / 2;
    return { count, battles: pairings * perPairing };
  }, [battlesPerPairing, selected]);
  const onToggle = (value: string, checked: boolean) =>
    setSelected((current) => {
      const next = new Set(current);
      if (checked) next.add(value);
      else next.delete(value);
      return next;
    });
  return (
    <form
      action={formAction}
      aria-busy={pending || undefined}
      className="stack"
      key={state.attempt ?? 0}
      onSubmit={(event) => {
        if (pending) event.preventDefault();
      }}
    >
      <FormError error={state.error} focus={(state.attempt ?? 0) > 0} />
      <label>
        Name
        <input
          defaultValue={state.name ?? ""}
          maxLength={255}
          name="name"
          required
          type="text"
        />
      </label>
      <div className="field">
        <span className="field-label">
          <label htmlFor="battles-per-pairing">
            Battles per pairing (1–10)
          </label>
          <HelpTip
            label="Battles per pairing"
            text="How many battles each pair of selected robot versions fights. More battles means steadier standings and a longer run."
          />
        </span>
        <input
          id="battles-per-pairing"
          max={10}
          min={1}
          name="battles_per_pairing"
          onChange={(event) => setBattlesPerPairing(event.target.value)}
          required
          type="number"
          value={battlesPerPairing}
        />
      </div>
      <label>
        Filter robots
        <input
          onChange={(event) => setQuery(event.target.value)}
          placeholder="Robot or owner name"
          type="search"
          value={query}
        />
      </label>
      <p aria-live="polite" className="muted">
        {summary.count} selected
        {summary.count >= 2
          ? ` · about ${summary.battles} battle${summary.battles === 1 ? "" : "s"} total`
          : " · pick at least two robot versions"}
      </p>
      <Picker
        heading="Your robots"
        items={own}
        onToggle={onToggle}
        query={query}
        selected={selected}
        userId={userId}
      />
      <Picker
        heading="Other people's robots"
        items={others}
        onToggle={onToggle}
        query={query}
        selected={selected}
        userId={userId}
      />
      <SubmitButton pendingLabel="Creating ladder…">
        Create private ladder
      </SubmitButton>
    </form>
  );
}
