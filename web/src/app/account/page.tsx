import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { CreateApiKeyForm } from "@/components/ApiKeyForms";
import { ChangePasswordForm } from "@/components/AuthForms";
import { ResponsiveTable } from "@/components/ResponsiveTable";
import { SubmitButton } from "@/components/SubmitButton";
import {
  listApiKeys,
  registrationConfig,
  type ApiKey,
} from "@/lib/api";
import { errorMessageForCode } from "@/lib/error-codes";
import { getCurrentUser, sessionToken } from "@/lib/session";

import { revokeApiKeyAction } from "../actions";

export const metadata: Metadata = { title: "Account" };

const SAVED_MESSAGES: Record<string, string> = {
  "1": "Password changed. Other sessions have been signed out.",
  "key-revoked": "API key revoked. It can no longer be used.",
  "github-linked": "GitHub account linked. You can sign in with GitHub.",
};

function keyStatus(key: ApiKey): string {
  if (key.revoked) return "Revoked";
  if (key.expires_at && new Date(key.expires_at) <= new Date()) {
    return "Expired";
  }
  return "Active";
}

export default async function AccountPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string; saved?: string }>;
}) {
  const user = await getCurrentUser().catch(() => null);
  if (!user) {
    redirect("/login?next=%2Faccount");
  }
  const { error, saved } = await searchParams;
  const errorText = errorMessageForCode(error);
  const token = await sessionToken();
  const { githubOAuthEnabled } = await registrationConfig();
  // A key-list failure must not lock the user out of changing their
  // password, so degrade this section instead of failing the page.
  let apiKeys: ApiKey[] = [];
  let apiKeysError = false;
  if (token) {
    try {
      apiKeys = await listApiKeys(token);
    } catch {
      apiKeysError = true;
    }
  }

  return (
    <div className="stack">
      <section className="card">
        <h1>Account</h1>
        <p className="muted">
          Signed in as {user.username} ({user.role}).
        </p>
        {saved && SAVED_MESSAGES[saved] ? (
          <p className="alert success" role="status">
            {SAVED_MESSAGES[saved]}
          </p>
        ) : null}
        {errorText ? (
          <p className="alert error" role="alert">
            {errorText}
          </p>
        ) : null}
        <h2>GitHub</h2>
        {user.github_login ? (
          <p className="muted">
            Linked to GitHub user {user.github_login}. You can sign
            in with GitHub.
          </p>
        ) : githubOAuthEnabled ? (
          <p>
            <Link
              className="button secondary"
              href="/login/github?link=1&next=%2Faccount"
            >
              Link GitHub account
            </Link>
          </p>
        ) : (
          <p className="muted">GitHub sign-in is not enabled yet.</p>
        )}
        <h2>Change password</h2>
        <p className="muted">
          Changing your password signs out other sessions and revokes
          all of your API keys.
        </p>
        <ChangePasswordForm initialError={undefined} />
      </section>

      <section className="card" id="api-keys">
        <h2>API keys</h2>
        <p className="muted">
          For scripts and AI agents iterating on a robot: upload,
          battle, read results, repeat. Start from{" "}
          <a href="/llms.txt">/llms.txt</a> or the{" "}
          <Link href="/help#agents">agent section in Help</Link>. Keys
          are shown once at creation; only hashes are stored. While
          testing, accounts are invite-only; with a key, the
          CLI/API flow works against this site&apos;s origin (see{" "}
          <a href="/llms.txt">/llms.txt</a>) or a local stack.
        </p>
        <CreateApiKeyForm />
        {apiKeysError ? (
          <p className="alert error" role="alert">
            Could not load your API keys right now. Creating a key may
            still work; reload to retry the list.
          </p>
        ) : apiKeys.length === 0 ? (
          <p className="muted">No API keys yet.</p>
        ) : (
          <ResponsiveTable label="API keys">
            <table>
              <thead>
                <tr>
                  <th scope="col">Name</th>
                  <th scope="col">Key</th>
                  <th scope="col">Scopes</th>
                  <th scope="col">Status</th>
                  <th scope="col">Expires</th>
                  <th scope="col">Last used</th>
                  <th scope="col">Action</th>
                </tr>
              </thead>
              <tbody>
                {apiKeys.map((key) => (
                  <tr key={key.id}>
                    <td>{key.name}</td>
                    <td>
                      <code>{key.key_prefix}…</code>
                    </td>
                    <td>{key.scopes.join(", ")}</td>
                    <td>{keyStatus(key)}</td>
                    <td>{key.expires_at?.slice(0, 10) ?? "Never"}</td>
                    <td>{key.last_used_at?.slice(0, 10) ?? "Never"}</td>
                    <td>
                      {keyStatus(key) === "Active" ? (
                        <details>
                          <summary>Revoke…</summary>
                          <form
                            action={revokeApiKeyAction.bind(null, key.id)}
                            className="stack"
                          >
                            <p className="muted">
                              Revoke “{key.name}”? Anything using it
                              stops working immediately.
                            </p>
                            <label className="checkbox">
                              <input name="confirm" required type="checkbox" />
                              I understand — revoke it.
                            </label>
                            <SubmitButton
                              className="button danger"
                              pendingLabel="Revoking…"
                            >
                              Revoke key
                            </SubmitButton>
                          </form>
                        </details>
                      ) : (
                        <span className="muted">—</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </ResponsiveTable>
        )}
      </section>
    </div>
  );
}
