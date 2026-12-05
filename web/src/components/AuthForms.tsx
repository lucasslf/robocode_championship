"use client";

import { useActionState } from "react";

import {
  changePasswordAction,
  loginAction,
  registerAction,
  resetPasswordAction,
} from "@/app/actions";
import type {
  ChangePasswordFormState,
  LoginFormState,
  RegisterFormState,
  ResetPasswordFormState,
} from "@/lib/form-state";

import { FormError } from "./FormError";
import { SubmitButton } from "./SubmitButton";

export function LoginForm({
  initialError,
  nextPath,
}: {
  initialError?: string;
  nextPath?: string | null;
}) {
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
      {nextPath ? <input name="next" type="hidden" value={nextPath} /> : null}
      <label>
        Username
        <input
          aria-invalid={state.error ? true : undefined}
          autoCapitalize="none"
          autoComplete="username"
          defaultValue={state.username ?? ""}
          name="username"
          required
          spellCheck={false}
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
          aria-describedby="username-hint"
          aria-invalid={state.error ? true : undefined}
          autoCapitalize="none"
          autoComplete="username"
          defaultValue={state.username ?? ""}
          maxLength={32}
          minLength={3}
          name="username"
          pattern="[A-Za-z0-9_.-]{3,32}"
          required
          spellCheck={false}
          title="3–32 characters: letters, digits, underscore, dot, or hyphen"
          type="text"
        />
        <span className="muted field-hint" id="username-hint">
          3–32 characters: letters, digits, underscore, dot, or hyphen.
        </span>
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

export function ChangePasswordForm({
  initialError,
}: {
  initialError?: string;
}) {
  const [state, formAction, pending] = useActionState<
    ChangePasswordFormState,
    FormData
  >(changePasswordAction, { error: initialError });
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
        Current password
        <input
          autoComplete="current-password"
          name="current_password"
          required
          type="password"
        />
      </label>
      <label>
        New password (at least 10 characters)
        <input
          autoComplete="new-password"
          minLength={10}
          name="new_password"
          required
          type="password"
        />
      </label>
      <SubmitButton pendingLabel="Changing password…">
        Change password
      </SubmitButton>
    </form>
  );
}

export function ResetPasswordForm({
  initialError,
}: {
  initialError?: string;
}) {
  const [state, formAction, pending] = useActionState<
    ResetPasswordFormState,
    FormData
  >(resetPasswordAction, { error: initialError });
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
        Reset token
        <input
          autoComplete="off"
          defaultValue={state.token ?? ""}
          name="token"
          required
          type="text"
        />
      </label>
      <label>
        New password (at least 10 characters)
        <input
          autoComplete="new-password"
          minLength={10}
          name="new_password"
          required
          type="password"
        />
      </label>
      <SubmitButton pendingLabel="Resetting password…">
        Reset password
      </SubmitButton>
    </form>
  );
}
