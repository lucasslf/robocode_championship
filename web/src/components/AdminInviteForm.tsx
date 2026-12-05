"use client";

import { useActionState } from "react";

import { createInviteAction, type InviteFormState } from "@/app/actions";

const initialState: InviteFormState = {};

export function AdminInviteForm() {
  const [state, formAction, pending] = useActionState(
    createInviteAction,
    initialState,
  );
  return (
    <form action={formAction} className="stack">
      <label>
        Expires in days (default 7)
        <input min="1" name="expires_in_days" type="number" />
      </label>
      <button className="button" disabled={pending} type="submit">
        {pending ? "Creating…" : "Create invite code"}
      </button>
      {state.error ? <p className="alert error">{state.error}</p> : null}
      {state.inviteCode ? (
        <p className="alert success">
          Invite code (shown once): <code>{state.inviteCode}</code>
        </p>
      ) : null}
    </form>
  );
}
