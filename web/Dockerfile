# Build context is the repo root (docker-compose.yml): the builder
# also copies cli/, docs/, and templates/ so the build can sync
# them into public/agent/ (web/scripts/sync-agent-assets.mjs) and
# the site serves the agent CLI/docs/template from its own origin.
FROM node:26-alpine@sha256:454d0b047f8c94058fee4e5c4c05c6ff84eb61989321c334cbb6f343f295a9eb AS deps
WORKDIR /app
COPY web/package.json web/package-lock.json ./
RUN npm ci

FROM node:26-alpine@sha256:454d0b047f8c94058fee4e5c4c05c6ff84eb61989321c334cbb6f343f295a9eb AS builder
WORKDIR /repo/web
COPY --from=deps /app/node_modules ./node_modules
COPY web ./
COPY cli/robocode.py ../cli/robocode.py
COPY docs/agents.md docs/agentic-cli.md docs/phase-1.5-agentic.md ../docs/
COPY docs/agent-skill/SKILL.md ../docs/agent-skill/SKILL.md
COPY templates/robot ../templates/robot
ENV NEXT_TELEMETRY_DISABLED=1
RUN npm run build

FROM node:26-alpine@sha256:454d0b047f8c94058fee4e5c4c05c6ff84eb61989321c334cbb6f343f295a9eb AS runner
WORKDIR /app
ENV NODE_ENV=production
ENV NEXT_TELEMETRY_DISABLED=1
ENV PORT=3000
ENV HOSTNAME=0.0.0.0
RUN addgroup -S nodejs && adduser -S nextjs -G nodejs
COPY --from=builder /repo/web/public ./public
COPY --from=builder --chown=nextjs:nodejs /repo/web/.next/standalone ./
COPY --from=builder --chown=nextjs:nodejs /repo/web/.next/static ./.next/static
USER nextjs
EXPOSE 3000
CMD ["node", "server.js"]
