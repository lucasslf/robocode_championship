"use client";

import { useActionState } from "react";

import { loginAction, registerAction } from "@/app/actions";
import type { LoginFormState, RegisterFormState } from "@/lib/form-state";

import { FormError } from "./FormError";
import { SubmitButton } from "./SubmitButton";

export function LoginForm({ initialError }: { initialError?: string }) {
  const [state, formAction, pending] = useActionState<LoginFormState, FormData>(
    loginAction,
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
      <label>
        Username
        <input
          aria-invalid={state.error ? true : undefined}
          autoComplete="username"
          defaultValue={state.username ?? ""}
          name="username"
          required
          type="text"
        />
      </label>
      <label>
        Password
        <input
          autoComplete="current-password"
          name="password"
          required
          type="password"
        />
      </label>
      <SubmitButton pendingLabel="Logging in…">Log in</SubmitButton>
    </form>
  );
}

export function RegisterForm({
  initialError,
  inviteRequired = true,
}: {
  initialError?: string;
  inviteRequired?: boolean;
}) {
  const [state, formAction, pending] = useActionState<
    RegisterFormState,
    FormData
  >(registerAction, { error: initialError });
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
        Username
        <input
          aria-invalid={state.error ? true : undefined}
          autoComplete="username"
          defaultValue={state.username ?? ""}
          name="username"
          required
          type="text"
        />
      </label>
      <label>
        Password (at least 10 characters)
        <input
          autoComplete="new-password"
          minLength={10}
          name="password"
          required
          type="password"
        />
      </label>
      {inviteRequired ? (
        <label>
          Invite code
          <input
            autoComplete="off"
            defaultValue={state.inviteCode ?? ""}
            name="invite_code"
            required
            type="text"
          />
        </label>
      ) : null}
      <SubmitButton pendingLabel="Creating account…">
        Create account
      </SubmitButton>
    </form>
  );
}
