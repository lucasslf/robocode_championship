# Web shell

Next.js + TypeScript frontend (app slice 3). The browser only talks to
this app; all robot-service calls happen server-side.

## Run locally

Start robot-service (or the full compose stack), then:

```bash
cd web
npm ci
ROBOT_SERVICE_URL=http://localhost:8080 npm run dev
```

Open <http://localhost:3000>. While testing, registration needs an
invite code from an admin (`POST /auth/invites` on robot-service);
when robot-service runs with `REGISTRATION_INVITE_REQUIRED=false`
(public launch), the register page drops the invite field. The UI
reads the gate from `GET /auth/registration-config` server-side and
fails closed (invite field shown) if robot-service is unreachable.

## Environment

- `ROBOT_SERVICE_URL` — server-side base URL of robot-service
  (default `http://localhost:8080`; compose sets
  `http://robot-service:8080`).
- `SESSION_COOKIE_SECURE` — optional `true`/`false` override for the
  session cookie's `Secure` flag (default: on in production).
- `DONATIONS_URL` — optional https URL of the voluntary-donations
  page linked from the ladder page. Unset (default) or invalid
  hides the donations card entirely; donations cover hosting and
  maintenance only and buy no competitive advantage.

The JWT from robot-service login is stored in an httpOnly cookie and
sent as `Authorization: Bearer` on server-side API calls. It is never
exposed to browser JavaScript.

## Checks

```bash
npm run typecheck
npm run build
```
