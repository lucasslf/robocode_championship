"use client";

import { useActionState } from "react";

import {
  createPasswordResetAction,
  type PasswordResetFormState,
} from "@/app/actions";

const initialState: PasswordResetFormState = {};

export function AdminPasswordResetForm({ userId }: { userId: string }) {
  const [state, formAction, pending] = useActionState(
    createPasswordResetAction.bind(null, userId),
    initialState,
  );
  return (
    <form action={formAction} className="stack">
      <button className="button secondary" disabled={pending} type="submit">
        {pending ? "Creating…" : "Password reset token"}
      </button>
      {state.error ? <p className="alert error">{state.error}</p> : null}
      {state.resetToken ? (
        <p className="alert success">
          Reset token (shown once, expires in 1 hour):{" "}
          <code>{state.resetToken}</code>
        </p>
      ) : null}
    </form>
  );
}
