"use client";

import { useActionState } from "react";

import { createInviteAction, type InviteFormState } from "@/app/actions";

import { FormError } from "./FormError";
import { SubmitButton } from "./SubmitButton";

const initialState: InviteFormState = {};

export function AdminInviteForm() {
  const [state, formAction, pending] = useActionState(
    createInviteAction,
    initialState,
  );
  return (
    <form
      action={formAction}
      aria-busy={pending || undefined}
      className="stack"
      onSubmit={(event) => {
        if (pending) event.preventDefault();
      }}
    >
      <label>
        Expires in days (default 7)
        <input
          defaultValue={state.expiresInDays ?? ""}
          min="1"
          name="expires_in_days"
          type="number"
        />
      </label>
      <SubmitButton pendingLabel="Creating…">Create invite code</SubmitButton>
      <FormError error={state.error} />
      {state.inviteCode ? (
        <p className="alert success" role="status">
          Invite code (shown once): <code>{state.inviteCode}</code>
        </p>
      ) : null}
    </form>
  );
}
