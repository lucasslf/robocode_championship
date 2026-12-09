// Server-side only: imported exclusively by Server Components and
// Server Actions. The browser never calls backend services directly.
import { headers } from "next/headers";
import { ApiError } from "./errors";
import { supportContactFromConfig } from "./contact";
import {
  githubOAuthEnabledFromConfig,
  inviteRequiredFromConfig,
} from "./registration";
import { chunkIds, collectPages } from "./pagination";
export { ApiError } from "./errors";
export type User = {
  id: string;
  username: string;
  role: "admin" | "player";
  github_login?: string | null;
};

export type RobotVersion = {
  id: string;
  robot_id: string;
  version_label: string | null;
  classname: string | null;
  file_name: string;
  url: string;
  is_active: boolean;
  created_at: string | null;
};

export type Robot = {
  id: string;
  name: string;
  file_name: string;
  url: string;
  owner_id: string | null;
  owner_username?: string | null;
  author_name?: string | null;
  author_markdown?: string | null;
  unclaimed?: boolean;
  ai_built: boolean;
  ladder_participation: boolean;
  private_ladder_allowed: boolean;
  active_version_id: string | null;
  active_version: RobotVersion | null;
  created_at: string | null;
  deleted_at: string | null;
};

export type AuthResponse = {
  user: User;
  token: string;
};

function robotServiceUrl(): string {
  return (process.env.ROBOT_SERVICE_URL ?? "http://localhost:8080").replace(
    /\/$/,
    "",
  );
}

function battleServiceUrl(): string {
  return (process.env.BATTLE_SERVICE_URL ?? "http://localhost:8082").replace(
    /\/$/,
    "",
  );
}

function championshipServiceUrl(): string {
  return (
    process.env.CHAMPIONSHIP_SERVICE_URL ?? "http://localhost:8081"
  ).replace(/\/$/, "");
}

type RequestOptions = {
  method?: string;
  token?: string;
  json?: unknown;
  formData?: FormData;
  service?: "robot" | "championship" | "battle";
  /** Seconds to reuse a GET response in the Next data cache. */
  revalidateSeconds?: number;
};

// Backend fetch bounds (#162): a wedged backend must not hang a
// web request forever or stream unbounded bytes into memory.
// Replay payloads are the largest legitimate responses (MBs).
const BACKEND_TIMEOUT_MS = 60_000;
const MAX_RESPONSE_BYTES = 32 * 1024 * 1024;

async function readTextCapped(response: Response): Promise<string> {
  if (!response.body) {
    return response.text();
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let text = "";
  let bytes = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    bytes += value.byteLength;
    if (bytes > MAX_RESPONSE_BYTES) {
      await reader.cancel().catch(() => undefined);
      throw new ApiError("Backend response too large", 502);
    }
    text += decoder.decode(value, { stream: true });
  }
  text += decoder.decode();
  return text;
}

async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const requestHeaders = new Headers();
  if (options.token) {
    requestHeaders.set("Authorization", `Bearer ${options.token}`);
  }
  // Forward the browser's address so backend rate limits bucket by
  // client, not by this web server. Caddy appends the real client
  // as the LAST X-Forwarded-For hop; forwarding only that hop means
  // a spoofed client-supplied prefix cannot pick a fresh bucket
  // (#94). robot-service only trusts it when TRUST_PROXY_HEADERS=true.
  try {
    const incoming = await headers();
    const forwardedFor = incoming.get("x-forwarded-for");
    const lastHop = forwardedFor?.split(",").at(-1)?.trim();
    if (lastHop) {
      requestHeaders.set("X-Forwarded-For", lastHop);
    }
  } catch {
    // Outside a request scope (build/prerender): nothing to forward.
  }
  let body: BodyInit | undefined;
  if (options.json !== undefined) {
    requestHeaders.set("Content-Type", "application/json");
    body = JSON.stringify(options.json);
  } else if (options.formData) {
    // Let fetch set the multipart boundary itself.
    body = options.formData;
  }

  let response: Response;
  const baseUrl =
    options.service === "championship"
      ? championshipServiceUrl()
      : options.service === "battle"
        ? battleServiceUrl()
        : robotServiceUrl();
  try {
    response = await fetch(`${baseUrl}${path}`, {
      method: options.method ?? "GET",
      headers: requestHeaders,
      body,
      ...(options.revalidateSeconds
        ? { next: { revalidate: options.revalidateSeconds } }
        : { cache: "no-store" as const }),
      // A hung backend must not hang the SSR render forever (#163).
      signal: AbortSignal.timeout(BACKEND_TIMEOUT_MS),
    });
  } catch {
    throw new ApiError(
      options.service === "championship"
        ? "Championship service is unavailable. Try again shortly."
        : options.service === "battle"
          ? "Battle service is unavailable. Try again shortly."
          : "Robot service is unavailable. Try again shortly.",
      503,
    );
  }

  if (response.status === 204) {
    return undefined as T;
  }

  const text = await readTextCapped(response);
  let data: unknown = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }

  if (!response.ok) {
    const message =
      data && typeof data === "object" && "error" in data
        ? String((data as { error: unknown }).error)
        : `Request failed (${response.status})`;
    throw new ApiError(message, response.status);
  }

  return data as T;
}

export function login(username: string, password: string) {
  return request<AuthResponse>("/auth/login", {
    method: "POST",
    json: { username, password },
  });
}

/**
 * Whether registration currently needs an invite code, per the
 * robot-service REGISTRATION_INVITE_REQUIRED flag. Fails closed
 * (invite field shown) if robot-service is unreachable or returns
 * anything unexpected; the backend enforces the gate either way.
 */
export async function registrationConfig(): Promise<{
  inviteRequired: boolean;
  githubOAuthEnabled: boolean;
}> {
  try {
    const data = await request<unknown>("/auth/registration-config");
    return {
      inviteRequired: inviteRequiredFromConfig(data),
      githubOAuthEnabled: githubOAuthEnabledFromConfig(data),
    };
  } catch {
    return { inviteRequired: true, githubOAuthEnabled: false };
  }
}

export async function registrationInviteRequired(): Promise<boolean> {
  return (await registrationConfig()).inviteRequired;
}

/**
 * Exchange a GitHub OAuth code via robot-service (#270). The
 * client secret stays there; this tier only forwards the code
 * after verifying its CSRF state cookie. A session token, when
 * passed, links the GitHub identity to that account.
 */
export function githubExchange(
  code: string,
  redirectUri: string,
  inviteCode?: string,
  linkToken?: string,
) {
  return request<AuthResponse & { created: boolean; linked: boolean }>(
    "/auth/github/exchange",
    {
      method: "POST",
      token: linkToken,
      json: {
        code,
        redirect_uri: redirectUri,
        ...(inviteCode ? { invite_code: inviteCode } : {}),
      },
    },
  );
}

/**
 * Published support / claim / takedown contact, per the
 * robot-service SUPPORT_CONTACT config. Null when unpublished (a
 * launch gate) or unreachable; the UI must say so, not invent one.
 */
export async function supportContact(): Promise<string | null> {
  try {
    const data = await request<unknown>("/auth/contact-config", {
      revalidateSeconds: 300,
    });
    return supportContactFromConfig(data);
  } catch {
    return null;
  }
}

export function register(
  username: string,
  password: string,
  inviteCode?: string,
) {
  return request<AuthResponse>("/auth/register", {
    method: "POST",
    json: {
      username,
      password,
      ...(inviteCode ? { invite_code: inviteCode } : {}),
    },
  });
}

export function changePassword(
  token: string,
  currentPassword: string,
  newPassword: string,
) {
  return request<AuthResponse>("/auth/password", {
    method: "POST",
    token,
    json: {
      current_password: currentPassword,
      new_password: newPassword,
    },
  });
}

export function resetPassword(token: string, newPassword: string) {
  return request<{ reset: boolean }>("/auth/password-reset", {
    method: "POST",
    json: { token, new_password: newPassword },
  });
}

export type ApiKey = {
  id: string;
  name: string;
  key_prefix: string;
  scopes: string[];
  expires_at: string | null;
  created_at: string | null;
  last_used_at: string | null;
  revoked: boolean;
  /** Plaintext, present only in the create response (shown once). */
  api_key?: string;
};

export async function listApiKeys(token: string): Promise<ApiKey[]> {
  const data = await request<{ api_keys: ApiKey[] }>("/auth/api-keys", {
    token,
  });
  return data.api_keys;
}

export function createApiKey(
  token: string,
  name: string,
  scopes: string[],
  expiresInDays?: number,
) {
  return request<ApiKey>("/auth/api-keys", {
    method: "POST",
    token,
    json: {
      name,
      scopes,
      ...(expiresInDays ? { expires_in_days: expiresInDays } : {}),
    },
  });
}

export function revokeApiKey(token: string, apiKeyId: string) {
  return request<void>(`/auth/api-keys/${encodeURIComponent(apiKeyId)}`, {
    method: "DELETE",
    token,
  });
}

export function createPasswordReset(token: string, userId: string) {
  return request<{ reset_token: string; expires_at: string }>(
    `/admin/users/${encodeURIComponent(userId)}/password-reset`,
    { method: "POST", token },
  );
}

export async function currentUser(token: string): Promise<User> {
  const data = await request<{ user: User }>("/auth/me", { token });
  return data.user;
}

export function listRobots(ownerId?: string): Promise<Robot[]> {
  // The catalog endpoint is bounded (default 100, max 200 per
  // page); the picker/name lookups need every robot, so page
  // through instead of silently truncating at page one.
  return collectPages<Robot>((limit, offset) => {
    const params = new URLSearchParams({
      limit: String(limit),
      offset: String(offset),
    });
    if (ownerId) params.set("owner_id", ownerId);
    return request<Robot[]>(`/robots/?${params}`);
  });
}

export function getRobot(robotId: string) {
  return request<Robot>(`/robots/${encodeURIComponent(robotId)}`);
}

export async function listVersionsBatch(
  robotIds: string[],
): Promise<Record<string, RobotVersion[]>> {
  // Chunked at the server's batch bound (200 ids); an over-large
  // ?ids= is a 400 upstream, never a silent truncation.
  const grouped: Record<string, RobotVersion[]> = {};
  for (const chunk of chunkIds(robotIds)) {
    const part = await request<Record<string, RobotVersion[]>>(
      `/robots/versions?ids=${chunk.map(encodeURIComponent).join(",")}`,
    );
    Object.assign(grouped, part);
  }
  return grouped;
}

export function listVersions(robotId: string): Promise<RobotVersion[]> {
  // Bounded endpoint; page through for the full version history.
  return collectPages<RobotVersion>((limit, offset) =>
    request<RobotVersion[]>(
      `/robots/${encodeURIComponent(robotId)}/versions?limit=${limit}&offset=${offset}`,
    ),
  );
}

export function createRobot(token: string, formData: FormData) {
  return request<Robot>("/robots/", { method: "POST", token, formData });
}

export function updateRobot(
  token: string,
  robotId: string,
  fields: {
    name: string;
    ladder_participation: boolean;
    private_ladder_allowed: boolean;
  },
) {
  return request<Robot>(`/robots/${encodeURIComponent(robotId)}`, {
    method: "PATCH",
    token,
    json: fields,
  });
}

export function updateAuthorMarkdown(
  token: string,
  robotId: string,
  authorMarkdown: string,
) {
  return request<Robot>(`/robots/${encodeURIComponent(robotId)}`, {
    method: "PATCH",
    token,
    json: { author_markdown: authorMarkdown },
  });
}

export function deleteRobot(token: string, robotId: string) {
  return request<void>(`/robots/${encodeURIComponent(robotId)}`, {
    method: "DELETE",
    token,
  });
}

export function createVersion(
  token: string,
  robotId: string,
  formData: FormData,
) {
  return request<RobotVersion>(
    `/robots/${encodeURIComponent(robotId)}/versions`,
    { method: "POST", token, formData },
  );
}

export function activateVersion(
  token: string,
  robotId: string,
  versionId: string,
) {
  return request<RobotVersion>(
    `/robots/${encodeURIComponent(robotId)}/versions/${encodeURIComponent(versionId)}/activate`,
    { method: "POST", token },
  );
}

export type ChampionshipEntry = {
  entry_id: string;
  robot_id: string;
  version_id: string;
  robot_name: string | null;
  version_label: string | null;
  /** Declaration snapshot at ladder creation; absent on entries
   * created before it was snapshotted. */
  ai_built?: boolean | null;
  owner_id: string | null;
  url: string | null;
};

export type ChampionshipStatus =
  | "pending"
  | "ready"
  | "invalid"
  | "started"
  | "finished"
  | "failed"
  | "deleted";

export type Championship = {
  id: string;
  name: string | null;
  status: ChampionshipStatus;
  robots: string[];
  entries: ChampionshipEntry[];
  participant_owner_ids: string[];
  battles_per_pairing: number;
  owner_id: string | null;
  visibility: string;
  created_at: string | null;
  updated_at: string | null;
};

export type BattleResultPayload = {
  robot_name?: string;
  score?: number | string;
  forfeit?: boolean;
  forfeit_reason?: string | null;
};

export type BattleResult = {
  battle_id: string;
  championship_id: string;
  robot_1: string;
  robot_2: string;
  status: "pending" | "retrying" | "finished" | "failed";
  robot_1_name: string | null;
  robot_2_name: string | null;
  /** AI-built declaration per side for mixed-surface markers;
   * null/absent = unknown (older payload), never assumed human. */
  robot_1_ai_built?: boolean | null;
  robot_2_ai_built?: boolean | null;
  score_1: number | null;
  score_2: number | null;
  /** Stored BattleResult payloads; forfeit/forfeit_reason explain
   * a battle that ended by forfeit instead of being fought (both
   * sides set = double forfeit, score 0-0). Absent on older
   * payloads. */
  result_1?: BattleResultPayload | null;
  result_2?: BattleResultPayload | null;
  finished_at: string | null;
  /** Private-ladder battle retry state; absent on older
   * championship-service payloads. attempts counts emitted
   * attempts (1 = original), failure_reason is the last
   * infra-before-start reason code, next_retry_at is set while
   * a retry is scheduled but not yet emitted. */
  attempts?: number;
  failure_reason?: string | null;
  next_retry_at?: string | null;
  /** Capture (console/paint/debug/stack traces) is owner-only
   * (issue #153); absent on older championship-service payloads,
   * which means no capture. */
  capture_access?: { robot_1: boolean; robot_2: boolean };
};

export type Standing = {
  /** Null when unscored (aps/rank_score null): unranked. */
  rank: number | null;
  robot_id: string;
  entry_id?: string;
  source_robot_id?: string | null;
  version_id?: string | null;
  version_label?: string | null;
  /** Entry snapshot; null/absent on older private ladders. */
  ai_built?: boolean | null;
  owner_id?: string | null;
  robot_name: string | null;
  aps: number | null;
  rank_score: number | null;
  coverage: number;
  pairings: number;
  pairings_possible: number;
  /** Defined (non-0-0) pairings and finished 0-0 battles (double
   * forfeits included). aps/rank_score are null when
   * scored_pairings is 0, even at full pairing coverage; absent
   * on older payloads. */
  scored_pairings?: number;
  no_score_pairings?: number;
  no_score_battles?: number;
  battles: number;
  /** Split of `battles`: vs current-division opponents (lines up
   * with pairings) + cross-division dual-counted/promotion
   * history. Absent on older payloads. */
  division_battles?: number;
  cross_division_battles?: number;
  total_score: number;
  provisional: boolean;
};

export type ChampionshipResults = {
  championship: Championship;
  battles: BattleResult[];
  standings: Standing[];
};

export function getChampionshipResults(
  championshipId: string,
  token?: string | null,
) {
  return request<ChampionshipResults>(
    `/championship/${encodeURIComponent(championshipId)}/results`,
    { service: "championship", token: token ?? undefined },
  );
}

export function listMyChampionships(token: string) {
  return request<Championship[]>("/championship/mine", {
    service: "championship",
    token,
  });
}

export function createPrivateLadder(
  token: string,
  fields: {
    name: string;
    battles_per_pairing: number;
    entries: { robot_id: string; version_id: string }[];
  },
) {
  return request<{ id: string }>("/championship/", {
    method: "POST",
    service: "championship",
    token,
    json: { ...fields, visibility: "private" },
  });
}

export function startChampionship(token: string, championshipId: string) {
  return request<unknown>(
    `/championship/${encodeURIComponent(championshipId)}/start`,
    { method: "POST", service: "championship", token },
  );
}

export type PublicLadderStanding = {
  /** Null when unscored (aps/rank_score null): unranked. */
  rank: number | null;
  robot_id: string;
  robot_name: string | null;
  owner_id: string | null;
  owner_username: string | null;
  author_name?: string | null;
  unclaimed?: boolean;
  ai_built: boolean;
  version_id: string | null;
  version_label: string | null;
  division: string;
  aps: number | null;
  rank_score: number | null;
  coverage: number;
  pairings: number;
  pairings_possible: number;
  /** Defined (non-0-0) pairings and finished 0-0 battles (double
   * forfeits included). aps/rank_score are null when
   * scored_pairings is 0, even at full pairing coverage; absent
   * on older payloads. */
  scored_pairings?: number;
  no_score_pairings?: number;
  no_score_battles?: number;
  battles: number;
  /** Split of `battles`: vs current-division opponents (lines up
   * with pairings) + cross-division dual-counted/promotion
   * history. Absent on older payloads. */
  division_battles?: number;
  cross_division_battles?: number;
  total_score: number;
  provisional: boolean;
};

export type PublicLadder = {
  ladder: string;
  name: string;
  last_promotion_at?: string | null;
  next_promotion_at?: string | null;
  divisions: {
    main: PublicLadderStanding[];
    access: PublicLadderStanding[];
  };
};

export type PublicLadders = {
  config: {
    main_cap: number;
    promotion_count: number;
    promotion_interval_days: number;
    access_rounds: number;
    main_rounds: number;
    battles_per_pairing: number;
  };
  last_promotion_at: string | null;
  /** last_promotion_at + promotion_interval_days, computed
   * server-side from the same due time the scheduler gates on.
   * Null until the promotion clock starts; may be in the past
   * if due but not yet ticked. Absent on older payloads. */
  next_promotion_at?: string | null;
  last_schedule_at: string | null;
  ladders: PublicLadder[];
};

export function getPublicLadders() {
  return request<PublicLadders>("/public-ladders/", {
    service: "championship",
  });
}

export type PublicLadderOpponent = {
  robot_id: string;
  robot_name: string | null;
  version_label: string | null;
  owner_username: string | null;
  author_name?: string | null;
  /** For the AI-built dot on mixed (mega) opponent rows. */
  ai_built?: boolean;
  division: string | null;
  aps: number | null;
  survival: number | null;
  bullet_damage: number | null;
  battles: number;
  /** 0-0 battles vs this opponent and forfeit attribution from
   * the stored result payloads; absent on older payloads. */
  no_score_battles?: number;
  forfeits?: number;
  opponent_forfeits?: number;
  forfeit_reasons?: string[];
  latest_battle_at: string | null;
  latest_battle_id: string | null;
  opponent_aps: number | null;
  opponent_rank: number | null;
};

export type PublicLadderRobotDetails = {
  ladder: string;
  ladder_name: string;
  robot: PublicLadderStanding;
  summary: {
    aps_ci: number | null;
    pwin: number | null;
    survival: number | null;
    bullet_damage: number | null;
    latest_battle_at: string | null;
    latest_battle_id: string | null;
  };
  opponents: PublicLadderOpponent[];
};

export function getPublicLadderRobotDetails(
  ladder: string,
  robotId: string,
) {
  return request<PublicLadderRobotDetails>(
    `/public-ladders/${encodeURIComponent(ladder)}/robots/${encodeURIComponent(robotId)}`,
    { service: "championship" },
  );
}

// --- Feeder/throw detection (issue #268, admin review only) -----------

export type FeederSignals = {
  bullet_damage_share: number | null;
  survival_share: number | null;
  ram_damage_per_battle: number | null;
  firsts_share: number | null;
  forfeits: number;
};

export type FeederFlag = {
  feeder_robot_id: string;
  feeder_robot_name: string | null;
  feeder_version_label: string | null;
  beneficiary_robot_id: string;
  beneficiary_robot_name: string | null;
  beneficiary_version_label: string | null;
  owner_username: string | null;
  battles: number;
  observed_percent: number;
  expected_percent: number;
  gap_points: number;
  feeder_field_aps: number;
  beneficiary_field_aps: number;
  battles_below_expected: number;
  latest_battle_id: string | null;
  latest_battle_at: string | null;
  signals: {
    vs_beneficiary: FeederSignals;
    vs_field: FeederSignals | null;
    forfeit_reasons_vs_beneficiary: string[];
  } | null;
};

export type FeederReport = {
  generated_at: string;
  thresholds: {
    min_pairing_battles: number;
    min_field_opponents: number;
    min_field_battles: number;
    min_gap_points: number;
    max_observed_percent: number;
    sustained_battle_gap: number;
  };
  robots_examined: number;
  same_owner_pairings_examined: number;
  flags: FeederFlag[];
};

export function getAdminFeederReport(token: string) {
  return request<FeederReport>("/public-ladders/admin/feeder-report", {
    service: "championship",
    token,
  });
}

// --- Admin janitor (slice 8) -------------------------------------------

export type AdminUser = User & {
  is_active: boolean;
  created_at: string | null;
  robot_count: number;
  active_api_key_count: number;
};

export type AdminInvite = {
  id: string;
  status: "pending" | "used" | "expired";
  created_by: string | null;
  used_by: string | null;
  created_at: string | null;
  expires_at: string | null;
  used_at: string | null;
};

export async function listAdminUsers(token: string): Promise<AdminUser[]> {
  const data = await request<{ users: AdminUser[] }>("/admin/users", {
    token,
  });
  return data.users;
}

export function deactivateUser(token: string, userId: string) {
  return request<{ user: AdminUser }>(
    `/admin/users/${encodeURIComponent(userId)}`,
    { method: "DELETE", token },
  );
}

export function reactivateUser(token: string, userId: string) {
  return request<{ user: AdminUser }>(
    `/admin/users/${encodeURIComponent(userId)}/reactivate`,
    { method: "POST", token },
  );
}

export async function listAdminRobots(token: string): Promise<Robot[]> {
  const data = await request<{ robots: Robot[] }>(
    "/admin/robots?include_deleted=true",
    { token },
  );
  return data.robots;
}

export function deleteAdminRobot(token: string, robotId: string) {
  return request<{ robot: Robot }>(
    `/admin/robots/${encodeURIComponent(robotId)}`,
    { method: "DELETE", token },
  );
}

export type RobotPurgeReport = {
  purged: boolean;
  robot_id: string;
  name: string;
  author_name: string | null;
  owner_id: string | null;
  unclaimed: boolean;
  versions_removed: number;
  jar_files_removed: number;
  jar_files_retained_shared: number;
  scope: string;
};

/**
 * Hard purge for takedown: admin session only, robot must already
 * be soft-deleted, exact name re-typed with a reason. Removes the
 * robot/version rows and stored jars in robot-service only.
 */
export function purgeAdminRobot(
  token: string,
  robotId: string,
  confirmRobotName: string,
  reason: string,
) {
  return request<{ purge: RobotPurgeReport }>(
    `/admin/robots/${encodeURIComponent(robotId)}/purge`,
    {
      method: "POST",
      token,
      json: { confirm_robot_name: confirmRobotName, reason },
    },
  );
}

export async function listAdminInvites(
  token: string,
): Promise<AdminInvite[]> {
  const data = await request<{ invites: AdminInvite[] }>("/admin/invites", {
    token,
  });
  return data.invites;
}

export function createInvite(token: string, expiresInDays?: number) {
  return request<{ invite_code: string; expires_at: string | null }>(
    "/auth/invites",
    {
      method: "POST",
      token,
      json: expiresInDays ? { expires_in_days: expiresInDays } : {},
    },
  );
}

export function revokeInvite(token: string, inviteId: string) {
  return request<void>(`/admin/invites/${encodeURIComponent(inviteId)}`, {
    method: "DELETE",
    token,
  });
}

export function listAdminChampionships(token: string) {
  return request<Championship[]>("/championship/admin", {
    service: "championship",
    token,
  });
}

export function deleteChampionship(token: string, championshipId: string) {
  return request<void>(
    `/championship/${encodeURIComponent(championshipId)}`,
    { method: "DELETE", service: "championship", token },
  );
}

// --- Battle visualizer (slice 10) ------------------------------------

export type ReplayRobot = {
  name: string;
  alive: boolean;
  x: number;
  y: number;
  heading: number;
  gunHeading: number;
  radarHeading: number;
  /** Radar heading before this turn's sweep; absent in old recordings. */
  prevRadarHeading?: number;
  velocity: number;
  energy: number;
  gunHeat: number;
  score: number;
  colors?: Partial<Record<"body" | "gun" | "radar" | "bullet" | "scan", string>>;
};

export type PaintOp = {
  op: "line" | "rect" | "oval" | "arc" | "polygon" | "polyline" | "text";
  x?: number; y?: number; w?: number; h?: number;
  x1?: number; y1?: number; x2?: number; y2?: number;
  points?: [number, number][];
  text?: string;
  /** #rrggbb or #rrggbbaa (alpha captured since issue #160). */
  color?: string;
  width?: number;
  fill?: boolean;
  start?: number;
  extent?: number;
  /** Robot font size in battlefield units, for text ops. */
  fontSize?: number;
  /** Stroke dash pattern in battlefield units. */
  dash?: number[];
  /** Clip rectangle [x, y, w, h] in battlefield coords. */
  clip?: [number, number, number, number];
};

export type ReplayCaptureEvent = {
  type: "console" | "paint" | "robot_error" | "debug_properties";
  round: number;
  turn: number;
  robot: string;
  text?: string;
  error?: string;
  stackTrace?: string;
  ops?: PaintOp[];
  properties?: Record<string, string>;
  /** Capture for this event hit a bound and was truncated. */
  truncated?: boolean;
};

export type ReplayBullet = {
  owner: string;
  x: number;
  y: number;
  /** Previous position (trail segment); absent in old recordings. */
  prevX?: number;
  prevY?: number;
  heading: number;
  power: number;
  /** Bullet color at fire time; absent in old recordings. */
  color?: string;
};

export type ReplayExplosion = ReplayBullet & {
  explosionTurnsLeft: number;
};

export type ReplayFrame = {
  round: number;
  turn: number;
  robots: ReplayRobot[];
  bullets: ReplayBullet[];
  explosions?: ReplayExplosion[];
};

/** Non-scan recording event for the requested round. */
export type ReplayTimelineEvent = {
  type: string;
  round: number;
  turn?: number;
  robot?: string;
  shooter?: string;
  victim?: string;
  killer?: string | null;
  cause?: string;
  winner?: string | null;
  damage?: number;
  power?: number;
  error?: string;
  reason?: string;
  [key: string]: unknown;
};

export type ReplayParticipant = {
  /** Unique participant identity (name, or name#2 for duplicates). */
  identity?: string;
  name: string;
  version: string | null;
  displayName: string;
};

export type BattleReplay = {
  battle_id: string;
  config: {
    battlefieldWidth: number;
    battlefieldHeight: number;
    rounds: number;
    robotSize?: number;
    hideEnemyNames?: boolean;
    bulletExplosionTurns?: number;
  };
  participants: string[];
  participantDetails?: ReplayParticipant[];
  round: number;
  rounds: number;
  stride: number;
  frames: ReplayFrame[];
  timelineEvents?: ReplayTimelineEvent[];
  /** Timeline payload hit the server cap; important events kept. */
  timelineTruncated?: boolean;
  /** battle_ended results, when the replay scan reached them. */
  battleResults?: {
    robotName: string;
    totalScore: number;
    [key: string]: unknown;
  }[];
  schemaVersion?: number;
  events?: ReplayCaptureEvent[];
  /** Capture payload hit the server cap and was truncated. */
  captureTruncated?: boolean;
};

export function getBattleResult(
  battleId: string,
  token?: string | null,
) {
  return request<BattleResult>(
    `/championship/battles/${encodeURIComponent(battleId)}`,
    { service: "championship", token: token ?? undefined },
  );
}

export function getBattleReplay(
  battleId: string,
  round: number,
  captureAccess?: { robot_1: boolean; robot_2: boolean },
  stride: 1 | 2 = 2,
) {
  // Participant indices (robot_1, robot_2 order) whose capture
  // data the viewer owns; battle-service defaults to none, so a
  // missing access object fails closed (issue #153).
  const capture = [
    captureAccess?.robot_1 ? "0" : null,
    captureAccess?.robot_2 ? "1" : null,
  ].filter(Boolean).join(",");
  const captureParam = capture ? `&capture=${capture}` : "";
  return request<BattleReplay>(
    `/battles/${encodeURIComponent(battleId)}/recording?round=${round}&stride=${stride}${captureParam}`,
    // Recordings are immutable; reuse for the controller's
    // 5-minute private-cache window instead of no-store (F12).
    // Capture rights are in the URL, so owner/non-owner payloads
    // cache separately, and battle authorization still runs
    // uncached before this fetch.
    { service: "battle", revalidateSeconds: 300 },
  );
}
