"use client";

import { useActionState } from "react";

import { createApiKeyAction, type ApiKeyFormState } from "@/app/actions";
import { API_KEY_SCOPES } from "@/lib/api-keys";

import { FormError } from "./FormError";
import { SubmitButton } from "./SubmitButton";

const initialState: ApiKeyFormState = {};

export function CreateApiKeyForm() {
  const [state, formAction, pending] = useActionState(
    createApiKeyAction,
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
        Key name
        <input
          autoComplete="off"
          defaultValue={state.name ?? ""}
          maxLength={64}
          name="name"
          placeholder="my agent"
          required
          type="text"
        />
      </label>
      <fieldset className="stack">
        <legend>Scopes</legend>
        {API_KEY_SCOPES.map((scope) => (
          <label className="checkbox" key={scope.value}>
            <input
              defaultChecked={scope.defaultChecked}
              name="scopes"
              type="checkbox"
              value={scope.value}
            />
            {scope.label}
          </label>
        ))}
        <p className="muted">
          Battle scopes are never granted by default — tick them only
          for a key that should run agent battles and spend your
          daily battle budget.
        </p>
      </fieldset>
      <label>
        Expires in days (default 365)
        <input max="3650" min="1" name="expires_in_days" type="number" />
      </label>
      <SubmitButton pendingLabel="Creating…">Create API key</SubmitButton>
      <FormError error={state.error} />
      {state.apiKey ? (
        <p className="alert success" role="status">
          API key (shown once — copy it now, only its hash is
          stored): <code>{state.apiKey}</code>
        </p>
      ) : null}
    </form>
  );
}
