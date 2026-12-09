# QA smoke coverage (#253)

The web app's automated tests are unit tests (`web/src/lib/*.test.ts`)
plus source-level component/route tests (`web/test/*.test.mjs`),
run in CI via `npm test`. There is no Playwright/browser suite:
it would need a browser download and a seeded full stack
(robot-service + championship-service + battle runner) in CI,
which is heavy for the value while the flows are covered below.

`web/test/smoke-flows.test.mjs` is the lightweight smoke harness:

- Pins the main-flow routes so a refactor cannot silently drop
  them: login, register, robot upload (`/robots/new`), robots,
  public-ladder robot page, battle replay (`/battles/[id]`),
  private ladder creation, account.
- Asserts home links into the flows, the replay page renders the
  battle visualizer, and the upload page renders a robot form.
- Live mode: with `SMOKE_BASE_URL` set, fetches `/`, `/login`,
  `/register`, `/help` from a running deployment and asserts they
  render HTML without error status:

  ```sh
  cd web && SMOKE_BASE_URL=https://<host> npm test
  ```

  Without the variable the live test skips, so CI stays hermetic.

Known gaps (unchanged): no authenticated browser flow
(login -> upload -> ladder -> replay end to end), no performance
tests for render-time parsing, and the battle-service suite runs
only in CI (Maven Central is blocked on the dev VM). A Playwright
smoke remains the follow-up if CI grows a seeded-stack job.
