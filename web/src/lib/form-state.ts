/**
 * Values echoed back to a form after a failed server action so the
 * user does not lose their input. Passwords and file contents are
 * never echoed: passwords must be retyped, and browsers do not let
 * a page restore a file input (only its name, as a hint).
 */

export type LoginFormState = {
  error?: string;
  attempt?: number;
  username?: string;
};

export type RegisterFormState = {
  error?: string;
  attempt?: number;
  username?: string;
  inviteCode?: string;
};

export type RobotFormState = {
  error?: string;
  attempt?: number;
  name?: string;
  aiBuilt?: string;
  ladderParticipation?: boolean;
  privateLadderAllowed?: boolean;
  fileName?: string;
};

export type VersionFormState = {
  error?: string;
  attempt?: number;
  activate?: boolean;
  fileName?: string;
};

export type SettingsFormState = {
  error?: string;
  attempt?: number;
  name?: string;
  ladderParticipation?: boolean;
  privateLadderAllowed?: boolean;
};

export type AuthorMarkdownFormState = {
  error?: string;
  attempt?: number;
  authorMarkdown?: string;
};

export type LadderFormState = {
  error?: string;
  attempt?: number;
  name?: string;
  battlesPerPairing?: string;
  entries?: string[];
};

function text(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === "string" ? value : "";
}

function fileName(formData: FormData): string | undefined {
  const file = formData.get("file");
  return file instanceof File && file.name ? file.name : undefined;
}

export function loginValues(formData: FormData): LoginFormState {
  return { username: text(formData, "username").trim() };
}

export function registerValues(formData: FormData): RegisterFormState {
  return {
    username: text(formData, "username").trim(),
    inviteCode: text(formData, "invite_code").trim(),
  };
}

export function robotValues(formData: FormData): RobotFormState {
  return {
    name: text(formData, "name"),
    aiBuilt: text(formData, "ai_built"),
    ladderParticipation: Boolean(formData.get("ladder_participation")),
    privateLadderAllowed: Boolean(formData.get("private_ladder_allowed")),
    fileName: fileName(formData),
  };
}

export function versionValues(formData: FormData): VersionFormState {
  return {
    activate: Boolean(formData.get("activate")),
    fileName: fileName(formData),
  };
}

export function settingsValues(formData: FormData): SettingsFormState {
  return {
    name: text(formData, "name"),
    ladderParticipation: Boolean(formData.get("ladder_participation")),
    privateLadderAllowed: Boolean(formData.get("private_ladder_allowed")),
  };
}

export function authorMarkdownValues(
  formData: FormData,
): AuthorMarkdownFormState {
  return { authorMarkdown: text(formData, "author_markdown") };
}

export function ladderValues(formData: FormData): LadderFormState {
  return {
    name: text(formData, "name"),
    battlesPerPairing: text(formData, "battles_per_pairing") || "1",
    entries: formData
      .getAll("entry")
      .filter((value): value is string => typeof value === "string"),
  };
}

export type ChangePasswordFormState = {
  error?: string;
  attempt?: number;
};

export type ResetPasswordFormState = {
  error?: string;
  attempt?: number;
  /** Echoed so a failed reset does not wipe the one-time token. */
  token?: string;
};

export function resetPasswordValues(
  formData: FormData,
): ResetPasswordFormState {
  return { token: text(formData, "token").trim() };
}
