# GitHub OAuth sign-in (#270)

Owner decision (2026-12-09): GitHub OAuth first for public
launch; non-developer audience is not a concern because
standings and battle recordings are open without an account.
Email signup can be added later if demand shows. Existing
username/password accounts keep working, and invite-era
accounts can link GitHub from the account page.

## How it works

- Web tier: `GET /login/github` mints a CSRF `state`, stores it
  (plus destination, optional invite code, link intent) in an
  httpOnly, SameSite=Lax, Secure-in-prod cookie scoped to
  `/login/github`, and redirects to GitHub. **No OAuth scopes
  are requested** — the token can only read the public profile.
- `GET /login/github/callback` verifies the state cookie and
  posts the code server-side to robot-service
  `POST /auth/github/exchange` (not Caddy-allowlisted).
- robot-service holds the client secret, exchanges the code,
  reads `GET https://api.github.com/user`, and discards the
  GitHub token (never stored). Identity is the GitHub numeric
  id (`user.github_id`, unique); `github_login` is display
  state, refreshed on login.
- Known GitHub id: logs that account in. Unknown id: creates
  an account named after the GitHub login (numeric suffix on
  collision/reserved names; a same-named password account is
  never auto-linked). OAuth-only accounts have no password.
- Authenticated link flow (account page) attaches the GitHub
  id to the current account; a GitHub id already linked
  elsewhere is a 409.
- Deactivated accounts are denied, same as password login.

## Invite gate / launch flip

OAuth is disabled unless all three env vars below are set.
While `REGISTRATION_INVITE_REQUIRED=true` (the soak), a *new*
GitHub account still needs a valid invite code (the register
page collects it); returning GitHub logins and linking do not.
Launch-day sequence (checklist section 3):

1. Create the GitHub OAuth app (below) and set the three env
   vars in the host `.env`; redeploy. Verify
   `GET /auth/registration-config` shows
   `github_oauth_enabled: true` and a linked/existing account
   can sign in with GitHub while invites still gate new ones.
2. On launch day, set `REGISTRATION_INVITE_REQUIRED=false`
   and restart robot-service. Open registration is then via
   GitHub OAuth (username/password registration also opens —
   decide at flip time whether to keep it; captcha/abuse
   gates are tracked separately).
3. Verify a fresh GitHub account registers with no invite,
   standings/replay work signed out, and flipping the flag
   back re-gates new accounts (retreat path).

## Operator setup (one time, owner)

1. GitHub → Settings → Developer settings → OAuth Apps →
   New OAuth App.
   - Application name: the public site name.
   - Homepage URL: `https://<DOMAIN>/`
   - Authorization callback URL:
     `https://<DOMAIN>/login/github/callback`
   - No webhook, no extra permissions/scopes.
2. Generate a client secret. Put in the host `.env` (never in
   git): `GITHUB_OAUTH_CLIENT_ID=...`,
   `GITHUB_OAUTH_CLIENT_SECRET=...`,
   `GITHUB_OAUTH_CALLBACK_URL=https://<DOMAIN>/login/github/callback`
   (must match the OAuth app exactly).
3. Redeploy (`docker compose -f docker-compose.prod.yml up -d`
   via the normal deploy). The secret is passed only to
   robot-service; web receives client id + callback URL.
4. Smoke: signed out, Continue with GitHub → consent shows no
   repository access → lands signed in; account page shows the
   linked login. Rotate the secret in GitHub + `.env` if it
   ever leaks; existing sessions are unaffected (our JWTs).
