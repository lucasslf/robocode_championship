"use client";

import { useActionState } from "react";

import { createPrivateLadderAction } from "@/app/actions";
import type { Robot, RobotVersion } from "@/lib/api";
import type { LadderFormState } from "@/lib/form-state";

import { FormError } from "./FormError";
import { HelpTip } from "./HelpTip";
import { SubmitButton } from "./SubmitButton";

export type RobotWithVersions = { robot: Robot; versions: RobotVersion[] };

function Picker({
  items,
  heading,
  userId,
  selected,
}: {
  items: RobotWithVersions[];
  heading: string;
  userId: string;
  selected: Set<string>;
}) {
  return (
    <fieldset className="stack">
      <legend>{heading}</legend>
      {items.length === 0 ? (
        <p className="muted">None.</p>
      ) : (
        items.map(({ robot, versions }) => {
          const allowed =
            robot.owner_id === userId || robot.private_ladder_allowed;
          return (
            <div className="card" key={robot.id}>
              <strong>{robot.name}</strong>{" "}
              <span className="badge">
                {robot.ai_built ? "AI-built" : "Human-built"}
              </span>
              {!allowed ? (
                <p className="muted">
                  Owner does not allow private ladder participation.
                </p>
              ) : versions.length === 0 ? (
                <p className="muted">No versions.</p>
              ) : (
                versions.map((version) => {
                  const value = `${robot.id}:${version.id}`;
                  return (
                    <label className="checkbox" key={version.id}>
                      <input
                        defaultChecked={selected.has(value)}
                        name="entry"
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
        })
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
  const selected = new Set(state.entries ?? []);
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
          defaultValue={state.battlesPerPairing ?? "1"}
          id="battles-per-pairing"
          max={10}
          min={1}
          name="battles_per_pairing"
          required
          type="number"
        />
      </div>
      <Picker heading="Your robots" items={own} selected={selected} userId={userId} />
      <Picker
        heading="Other people's robots"
        items={others}
        selected={selected}
        userId={userId}
      />
      <SubmitButton pendingLabel="Creating ladder…">
        Create private ladder
      </SubmitButton>
    </form>
  );
}
