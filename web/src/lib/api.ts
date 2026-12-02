// Server-side only: imported exclusively by Server Components and
// Server Actions. The browser never calls backend services directly.
export type User = {
  id: string;
  username: string;
  role: "admin" | "player";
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

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

function robotServiceUrl(): string {
  return (process.env.ROBOT_SERVICE_URL ?? "http://localhost:8080").replace(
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
  service?: "robot" | "championship";
};

async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const headers = new Headers();
  if (options.token) {
    headers.set("Authorization", `Bearer ${options.token}`);
  }
  let body: BodyInit | undefined;
  if (options.json !== undefined) {
    headers.set("Content-Type", "application/json");
    body = JSON.stringify(options.json);
  } else if (options.formData) {
    // Let fetch set the multipart boundary itself.
    body = options.formData;
  }

  let response: Response;
  const baseUrl =
    options.service === "championship"
      ? championshipServiceUrl()
      : robotServiceUrl();
  try {
    response = await fetch(`${baseUrl}${path}`, {
      method: options.method ?? "GET",
      headers,
      body,
      cache: "no-store",
    });
  } catch {
    throw new ApiError(
      options.service === "championship"
        ? "Championship service is unavailable. Try again shortly."
        : "Robot service is unavailable. Try again shortly.",
      503,
    );
  }

  if (response.status === 204) {
    return undefined as T;
  }

  const text = await response.text();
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

export function register(username: string, password: string, inviteCode: string) {
  return request<AuthResponse>("/auth/register", {
    method: "POST",
    json: { username, password, invite_code: inviteCode },
  });
}

export async function currentUser(token: string): Promise<User> {
  const data = await request<{ user: User }>("/auth/me", { token });
  return data.user;
}

export function listRobots(ownerId?: string) {
  const query = ownerId ? `?owner_id=${encodeURIComponent(ownerId)}` : "";
  return request<Robot[]>(`/robots/${query}`);
}

export function getRobot(robotId: string) {
  return request<Robot>(`/robots/${encodeURIComponent(robotId)}`);
}

export function listVersions(robotId: string) {
  return request<RobotVersion[]>(
    `/robots/${encodeURIComponent(robotId)}/versions`,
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

export type Championship = {
  id: string;
  name: string | null;
  status: string;
  robots: string[];
  owner_id: string | null;
  visibility: string;
  created_at: string | null;
  updated_at: string | null;
};

export type BattleResult = {
  battle_id: string;
  championship_id: string;
  robot_1: string;
  robot_2: string;
  status: string;
  robot_1_name: string | null;
  robot_2_name: string | null;
  score_1: number | null;
  score_2: number | null;
  finished_at: string | null;
};

export type Standing = {
  rank: number;
  robot_id: string;
  robot_name: string | null;
  aps: number | null;
  pairings: number;
  battles: number;
  total_score: number;
};

export type ChampionshipResults = {
  championship: Championship;
  battles: BattleResult[];
  standings: Standing[];
};

export function listChampionships() {
  return request<Championship[]>("/championship/", {
    service: "championship",
  });
}

export function getChampionshipResults(championshipId: string) {
  return request<ChampionshipResults>(
    `/championship/${encodeURIComponent(championshipId)}/results`,
    { service: "championship" },
  );
}
