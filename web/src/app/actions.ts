"use server";

import { revalidatePath } from "next/cache";
import { redirect } from "next/navigation";

import {
  activateVersion,
  changePassword,
  createApiKey,
  createPasswordReset,
  createInvite,
  createPrivateLadder,
  createRobot,
  createVersion,
  deactivateUser,
  deleteAdminRobot,
  deleteChampionship,
  deleteRobot,
  login,
  purgeAdminRobot,
  reactivateUser,
  register,
  resetPassword,
  revokeApiKey,
  revokeInvite,
  startChampionship,
  updateAuthorMarkdown,
  updateRobot,
} from "@/lib/api";
import { parseApiKeyScopes } from "@/lib/api-keys";
import {
  authorMarkdownValues,
  ladderValues,
  loginValues,
  registerValues,
  resetPasswordValues,
  robotValues,
  settingsValues,
  versionValues,
  type AuthorMarkdownFormState,
  type ChangePasswordFormState,
  type LadderFormState,
  type LoginFormState,
  type RegisterFormState,
  type ResetPasswordFormState,
  type RobotFormState,
  type SettingsFormState,
  type VersionFormState,
} from "@/lib/form-state";
import {
  CONFIRM_REQUIRED_MESSAGE,
  errorCodeFor,
} from "@/lib/error-codes";
import { safeNextPath } from "@/lib/next-path";
import {
  clearSession,
  errorMessage,
  requireAdmin,
  requireUser,
  setSession,
  withError,
} from "@/lib/session";

function field(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === "string" ? value.trim() : "";
}

/** Backend jar cap (robot-service scanner MAX_JAR_BYTES). */
const MAX_JAR_BYTES = 1_048_576;

function jarFile(formData: FormData): File {
  const file = formData.get("file");
  if (!(file instanceof File) || file.size === 0) {
    throw new Error("Choose a robot jar to upload.");
  }
  if (file.size > MAX_JAR_BYTES) {
    throw new Error(
      "That jar is over the 1 MB limit. Upload a self-contained jar under 1 MB.",
    );
  }
  if (!file.name.toLowerCase().endsWith(".jar")) {
    throw new Error("Choose a .jar file.");
  }
  return file;
}

export async function loginAction(
  previous: LoginFormState,
  formData: FormData,
): Promise<LoginFormState> {
  try {
    const { token } = await login(
      field(formData, "username"),
      String(formData.get("password") ?? ""),
    );
    await setSession(token);
  } catch (error) {
    // Echo the username back so a typo does not wipe the form; the
    // password is never echoed.
    return {
      ...loginValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  redirect(safeNextPath(formData.get("next")) ?? "/robots");
}

export async function registerAction(
  previous: RegisterFormState,
  formData: FormData,
): Promise<RegisterFormState> {
  try {
    const { token } = await register(
      field(formData, "username"),
      String(formData.get("password") ?? ""),
      field(formData, "invite_code"),
    );
    await setSession(token);
  } catch (error) {
    return {
      ...registerValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  redirect("/robots");
}

export async function logoutAction(): Promise<void> {
  await clearSession();
  redirect("/");
}

export async function createRobotAction(
  previous: RobotFormState,
  formData: FormData,
): Promise<RobotFormState> {
  const { token } = await requireUser();
  let robotId: string;
  try {
    const aiBuilt = field(formData, "ai_built");
    if (aiBuilt !== "true" && aiBuilt !== "false") {
      throw new Error("Declare whether AI was used to build this robot.");
    }
    const upload = new FormData();
    upload.set("file", jarFile(formData));
    upload.set("ai_built", aiBuilt);
    const name = field(formData, "name");
    if (name) upload.set("name", name);
    upload.set(
      "ladder_participation",
      formData.get("ladder_participation") ? "true" : "false",
    );
    upload.set(
      "private_ladder_allowed",
      formData.get("private_ladder_allowed") ? "true" : "false",
    );
    const robot = await createRobot(token, upload);
    robotId = robot.id;
  } catch (error) {
    return {
      ...robotValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  revalidatePath("/robots");
  redirect(`/robots/${robotId}?uploaded=1`);
}

export async function updateRobotAction(
  robotId: string,
  previous: SettingsFormState,
  formData: FormData,
): Promise<SettingsFormState> {
  const { token } = await requireUser();
  try {
    await updateRobot(token, robotId, {
      name: field(formData, "name"),
      ladder_participation: Boolean(formData.get("ladder_participation")),
      private_ladder_allowed: Boolean(
        formData.get("private_ladder_allowed"),
      ),
    });
  } catch (error) {
    return {
      ...settingsValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?saved=1`);
}

export async function updateAuthorMarkdownAction(
  robotId: string,
  previous: AuthorMarkdownFormState,
  formData: FormData,
): Promise<AuthorMarkdownFormState> {
  const { token } = await requireUser();
  try {
    await updateAuthorMarkdown(
      token,
      robotId,
      String(formData.get("author_markdown") ?? ""),
    );
  } catch (error) {
    return {
      ...authorMarkdownValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?saved=1`);
}

export async function deleteRobotAction(robotId: string): Promise<void> {
  const { token } = await requireUser();
  try {
    await deleteRobot(token, robotId);
  } catch (error) {
    redirect(
      withError(
        `/robots/${robotId}`,
        errorCodeFor(error, "robot-delete-failed"),
      ),
    );
  }
  revalidatePath("/robots");
  redirect("/robots?deleted=1");
}

export async function createVersionAction(
  robotId: string,
  previous: VersionFormState,
  formData: FormData,
): Promise<VersionFormState> {
  const { token } = await requireUser();
  let versionState = "inactive";
  try {
    const upload = new FormData();
    upload.set("file", jarFile(formData));
    const activate = Boolean(formData.get("activate"));
    upload.set("activate", activate ? "true" : "false");
    await createVersion(token, robotId, upload);
    versionState = activate ? "activated" : "inactive";
  } catch (error) {
    return {
      ...versionValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?version=${versionState}`);
}

export async function activateVersionAction(
  robotId: string,
  versionId: string,
): Promise<void> {
  const { token } = await requireUser();
  try {
    await activateVersion(token, robotId, versionId);
  } catch (error) {
    redirect(
      withError(
        `/robots/${robotId}`,
        errorCodeFor(error, "version-activate-failed"),
      ),
    );
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?version=activated`);
}


function parseEntries(formData: FormData) {
  const name = field(formData, "name");
  if (!name) throw new Error("Give it a name.");
  const battlesPerPairing = Number(formData.get("battles_per_pairing") ?? "1");
  if (
    !Number.isInteger(battlesPerPairing) ||
    battlesPerPairing < 1 ||
    battlesPerPairing > 10
  ) {
    throw new Error("Battles per pairing must be between 1 and 10.");
  }
  const entries = formData
    .getAll("entry")
    .filter((value): value is string => typeof value === "string")
    .map((value) => {
      const [robotId, versionId] = value.split(":");
      return { robot_id: robotId, version_id: versionId };
    })
    .filter((entry) => entry.robot_id && entry.version_id);
  if (entries.length < 2) {
    throw new Error("Pick at least two robot versions.");
  }
  return { name, battles_per_pairing: battlesPerPairing, entries };
}

export async function createPrivateLadderAction(
  previous: LadderFormState,
  formData: FormData,
): Promise<LadderFormState> {
  const { token } = await requireUser();
  let ladderId: string;
  try {
    const ladder = await createPrivateLadder(token, parseEntries(formData));
    ladderId = ladder.id;
  } catch (error) {
    return {
      ...ladderValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  revalidatePath("/ladders");
  redirect(`/ladders/${ladderId}`);
}

export async function startLadderAction(ladderId: string): Promise<void> {
  const { token } = await requireUser();
  try {
    await startChampionship(token, ladderId);
  } catch (error) {
    redirect(
      withError(
        `/ladders/${ladderId}`,
        errorCodeFor(error, "ladder-start-failed"),
      ),
    );
  }
  revalidatePath("/ladders");
  revalidatePath(`/ladders/${ladderId}`);
  redirect(`/ladders/${ladderId}?started=1`);
}

// --- Admin janitor (slice 8) -------------------------------------------
// Destructive actions require the confirm checkbox from the admin
// page's <details> step; the backend re-checks the admin role.

function requireConfirmed(formData: FormData): void {
  if (!formData.get("confirm")) {
    throw new Error(CONFIRM_REQUIRED_MESSAGE);
  }
}

export async function deactivateUserAction(
  userId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireAdmin();
  try {
    requireConfirmed(formData);
    await deactivateUser(token, userId);
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "user-deactivate-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=user-deactivated");
}

export async function reactivateUserAction(userId: string): Promise<void> {
  const { token } = await requireAdmin();
  try {
    await reactivateUser(token, userId);
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "user-reactivate-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=user-reactivated");
}

export async function deleteAdminRobotAction(
  robotId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireAdmin();
  try {
    requireConfirmed(formData);
    await deleteAdminRobot(token, robotId);
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "admin-robot-delete-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=robot-deleted");
}

export async function purgeAdminRobotAction(
  robotId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireAdmin();
  try {
    requireConfirmed(formData);
    // Backend re-checks: soft-deleted first, exact name, reason.
    await purgeAdminRobot(
      token,
      robotId,
      field(formData, "confirm_robot_name"),
      field(formData, "reason"),
    );
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "admin-robot-purge-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=robot-purged");
}

export async function deleteChampionshipAction(
  championshipId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireAdmin();
  try {
    requireConfirmed(formData);
    await deleteChampionship(token, championshipId);
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "ladder-delete-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=ladder-deleted");
}

export async function revokeInviteAction(
  inviteId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireAdmin();
  try {
    requireConfirmed(formData);
    await revokeInvite(token, inviteId);
  } catch (error) {
    redirect(withError("/admin", errorCodeFor(error, "invite-revoke-failed")));
  }
  revalidatePath("/admin");
  redirect("/admin?saved=invite-revoked");
}

export type InviteFormState = {
  inviteCode?: string;
  error?: string;
  expiresInDays?: string;
};

export async function createInviteAction(
  _previous: InviteFormState,
  formData: FormData,
): Promise<InviteFormState> {
  const { token } = await requireAdmin();
  const rawDays = field(formData, "expires_in_days");
  const expiresInDays = rawDays ? Number(rawDays) : undefined;
  if (
    expiresInDays !== undefined &&
    (!Number.isInteger(expiresInDays) || expiresInDays <= 0)
  ) {
    return {
      error: "Expiry must be a positive number of days.",
      expiresInDays: rawDays,
    };
  }
  try {
    const { invite_code } = await createInvite(token, expiresInDays);
    revalidatePath("/admin");
    // Returned to the form state only — never put in a URL, since the
    // plaintext code is shown exactly once.
    return { inviteCode: invite_code };
  } catch (error) {
    return { error: errorMessage(error), expiresInDays: rawDays };
  }
}


export async function changePasswordAction(
  previous: ChangePasswordFormState,
  formData: FormData,
): Promise<ChangePasswordFormState> {
  const { token } = await requireUser("/account");
  try {
    const { token: freshToken } = await changePassword(
      token,
      String(formData.get("current_password") ?? ""),
      String(formData.get("new_password") ?? ""),
    );
    // The old session token was revoked by the change; swap cookie.
    await setSession(freshToken);
  } catch (error) {
    return {
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  redirect("/account?saved=1");
}

export async function resetPasswordAction(
  previous: ResetPasswordFormState,
  formData: FormData,
): Promise<ResetPasswordFormState> {
  try {
    await resetPassword(
      field(formData, "token"),
      String(formData.get("new_password") ?? ""),
    );
  } catch (error) {
    return {
      ...resetPasswordValues(formData),
      error: errorMessage(error),
      attempt: (previous.attempt ?? 0) + 1,
    };
  }
  redirect("/login?reset=1");
}

export type PasswordResetFormState = {
  resetToken?: string;
  error?: string;
};

export async function createPasswordResetAction(
  userId: string,
  _previous: PasswordResetFormState,
  _formData: FormData,
): Promise<PasswordResetFormState> {
  const { token } = await requireAdmin();
  try {
    const { reset_token } = await createPasswordReset(token, userId);
    // Returned to form state only, never a URL: shown exactly once.
    return { resetToken: reset_token };
  } catch (error) {
    return { error: errorMessage(error) };
  }
}

export type ApiKeyFormState = {
  apiKey?: string;
  error?: string;
  name?: string;
};

/** Create an API key for the signed-in user (Account page). The
 * plaintext is returned to form state only — never a URL — because
 * it is shown exactly once; only its hash is stored server-side. */
export async function createApiKeyAction(
  _previous: ApiKeyFormState,
  formData: FormData,
): Promise<ApiKeyFormState> {
  const { token } = await requireUser("/account");
  const name = field(formData, "name");
  const scopes = parseApiKeyScopes(formData.getAll("scopes"));
  const rawDays = field(formData, "expires_in_days");
  const expiresInDays = rawDays ? Number(rawDays) : undefined;
  if (!name) {
    return { error: "Give the key a name so you can recognise it later." };
  }
  if (scopes.length === 0) {
    return { error: "Pick at least one scope for the key.", name };
  }
  if (
    expiresInDays !== undefined &&
    (!Number.isInteger(expiresInDays) || expiresInDays <= 0 || expiresInDays > 3650)
  ) {
    return { error: "Expiry must be a positive number of days (max 3650).", name };
  }
  try {
    const created = await createApiKey(token, name, scopes, expiresInDays);
    revalidatePath("/account");
    return { apiKey: created.api_key, name };
  } catch (error) {
    return { error: errorMessage(error), name };
  }
}

export async function revokeApiKeyAction(
  apiKeyId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireUser("/account");
  try {
    requireConfirmed(formData);
    await revokeApiKey(token, apiKeyId);
  } catch (error) {
    redirect(withError("/account", errorCodeFor(error, "api-key-revoke-failed")));
  }
  revalidatePath("/account");
  redirect("/account?saved=key-revoked");
}
