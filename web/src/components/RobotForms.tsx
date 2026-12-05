"use client";

import { useActionState, useId, useState } from "react";

import {
  createRobotAction,
  createVersionAction,
  updateRobotAction,
} from "@/app/actions";
import type {
  RobotFormState,
  SettingsFormState,
  VersionFormState,
} from "@/lib/form-state";

import { FormError } from "./FormError";
import { HelpTip } from "./HelpTip";
import { SubmitButton } from "./SubmitButton";

const MAX_JAR_BYTES = 1_048_576;

function JarField({ fileName }: { fileName?: string }) {
  const jarId = useId();
  const hintId = useId();
  const [fileError, setFileError] = useState<string | null>(null);
  return (
    <div className="field">
      <span className="field-label">
        <label htmlFor={jarId}>Robot jar</label>
        <HelpTip
          label="Robot jar"
          text="A self-contained jar with the robot class and its properties file. Name and version are inferred from it."
        />
      </span>
      <input
        accept=".jar"
        aria-describedby={hintId}
        aria-invalid={fileError ? true : undefined}
        id={jarId}
        name="file"
        onChange={(event) => {
          const file = event.target.files?.[0];
          let error: string | null = null;
          if (file && file.size > MAX_JAR_BYTES) {
            error = `That jar is ${(file.size / 1_048_576).toFixed(1)} MB — over the 1 MB limit.`;
          } else if (file && !file.name.toLowerCase().endsWith(".jar")) {
            error = "Choose a .jar file.";
          }
          setFileError(error);
          event.target.setCustomValidity(error ?? "");
        }}
        required
        type="file"
      />
      <span className="muted field-hint" id={hintId}>
        Self-contained jar with properties file, max 1 MB.
      </span>
      {fileError ? (
        <span className="alert error" role="alert">
          {fileError}
        </span>
      ) : null}
      {fileName ? (
        <span className="muted">
          Browsers cannot restore a file choice — please choose{" "}
          <code>{fileName}</code> again.
        </span>
      ) : null}
    </div>
  );
}

export function NewRobotForm({ initialError }: { initialError?: string }) {
  const [state, formAction, pending] = useActionState<RobotFormState, FormData>(
    createRobotAction,
    { error: initialError },
  );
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
      <JarField fileName={state.fileName} />
      <label>
        Name (optional)
        <input
          defaultValue={state.name ?? ""}
          maxLength={64}
          name="name"
          type="text"
        />
      </label>
      <fieldset>
        <legend>Was AI used to build this robot?</legend>
        <label className="checkbox">
          <input
            defaultChecked={state.aiBuilt === "false"}
            name="ai_built"
            required
            type="radio"
            value="false"
          />
          No — human-built
        </label>
        <label className="checkbox">
          <input
            defaultChecked={state.aiBuilt === "true"}
            name="ai_built"
            required
            type="radio"
            value="true"
          />
          Yes — AI-built
        </label>
        <p className="alert">
          This choice is permanent for you: it decides whether the robot
          competes on the human or the AI ladder (every robot also
          enters mega), and only an admin can correct it later.
        </p>
      </fieldset>
      <div className="checkbox-row">
        <label className="checkbox">
          <input
            defaultChecked={state.ladderParticipation ?? true}
            name="ladder_participation"
            type="checkbox"
          />
          Participate in the public ladder system
        </label>
        <HelpTip
          label="Public ladder participation"
          text="The active version starts in access and can qualify for main. Turn off for a private-only robot."
        />
      </div>
      <div className="checkbox-row">
        <label className="checkbox">
          <input
            defaultChecked={state.privateLadderAllowed ?? false}
            name="private_ladder_allowed"
            type="checkbox"
          />
          Allow other players to include it in private ladders
        </label>
        <HelpTip
          label="Private ladder permission"
          text="Other players can snapshot this robot into private ladders."
        />
      </div>
      <p className="muted">
        After upload, a ladder robot starts in the access division with
        a provisional ranking; battles are scheduled automatically and
        its division, rank and battle progress show on its page.
      </p>
      <SubmitButton pendingLabel="Creating robot…">Create robot</SubmitButton>
    </form>
  );
}

export function VersionForm({ robotId }: { robotId: string }) {
  const [state, formAction, pending] = useActionState<
    VersionFormState,
    FormData
  >(createVersionAction.bind(null, robotId), {});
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
      <p className="alert">
        Warning: activating a new version vacates any main-division
        spot and resets the robot to the access division with a
        fresh record. Upload without activating to keep the current
        version competing.
      </p>
      <JarField fileName={state.fileName} />
      <label className="checkbox">
        <input
          defaultChecked={state.activate ?? true}
          name="activate"
          type="checkbox"
        />
        Activate this version immediately
      </label>
      <SubmitButton pendingLabel="Uploading version…">
        Upload version
      </SubmitButton>
    </form>
  );
}

export function SettingsForm({
  aiBuilt,
  robotId,
  name,
  ladderParticipation,
  privateLadderAllowed,
}: {
  aiBuilt: boolean;
  robotId: string;
  name: string;
  ladderParticipation: boolean;
  privateLadderAllowed: boolean;
}) {
  const [state, formAction, pending] = useActionState<
    SettingsFormState,
    FormData
  >(updateRobotAction.bind(null, robotId), {});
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
          defaultValue={state.name ?? name}
          maxLength={64}
          name="name"
          required
          type="text"
        />
      </label>
      <label className="checkbox">
        <input
          defaultChecked={state.ladderParticipation ?? ladderParticipation}
          name="ladder_participation"
          type="checkbox"
        />
        Participate in the public ladder system
      </label>
      <p className="muted">
        Turning this off removes the robot from the public
        ladders; turning it back on starts again from the access
        division. The AI-built declaration ({aiBuilt ? "AI-built" : "human-built"})
        cannot be changed here — only an admin can correct it.
      </p>
      <label className="checkbox">
        <input
          defaultChecked={state.privateLadderAllowed ?? privateLadderAllowed}
          name="private_ladder_allowed"
          type="checkbox"
        />
        Allow other players to include it in private ladders
      </label>
      <SubmitButton pendingLabel="Saving…">Save settings</SubmitButton>
    </form>
  );
}
