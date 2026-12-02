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

Open <http://localhost:3000>. Registration needs an invite code from an
admin (`POST /auth/invites` on robot-service).

## Environment

- `ROBOT_SERVICE_URL` — server-side base URL of robot-service
  (default `http://localhost:8080`; compose sets
  `http://robot-service:8080`).
- `SESSION_COOKIE_SECURE` — optional `true`/`false` override for the
  session cookie's `Secure` flag (default: on in production).

The JWT from robot-service login is stored in an httpOnly cookie and
sent as `Authorization: Bearer` on server-side API calls. It is never
exposed to browser JavaScript.

## Checks

```bash
npm run typecheck
npm run build
```
