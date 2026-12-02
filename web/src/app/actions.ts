"use server";

import { revalidatePath } from "next/cache";
import { redirect } from "next/navigation";

import {
  activateVersion,
  createRobot,
  createVersion,
  deleteRobot,
  login,
  register,
  updateRobot,
} from "@/lib/api";
import {
  clearSession,
  requireUser,
  setSession,
  withError,
} from "@/lib/session";

function field(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === "string" ? value.trim() : "";
}

function jarFile(formData: FormData): File {
  const file = formData.get("file");
  if (!(file instanceof File) || file.size === 0) {
    throw new Error("Choose a robot jar to upload.");
  }
  return file;
}

export async function loginAction(formData: FormData): Promise<void> {
  try {
    const { token } = await login(
      field(formData, "username"),
      String(formData.get("password") ?? ""),
    );
    await setSession(token);
  } catch (error) {
    redirect(withError("/login", error));
  }
  redirect("/robots");
}

export async function registerAction(formData: FormData): Promise<void> {
  try {
    const { token } = await register(
      field(formData, "username"),
      String(formData.get("password") ?? ""),
      field(formData, "invite_code"),
    );
    await setSession(token);
  } catch (error) {
    redirect(withError("/register", error));
  }
  redirect("/robots");
}

export async function logoutAction(): Promise<void> {
  await clearSession();
  redirect("/");
}

export async function createRobotAction(formData: FormData): Promise<void> {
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
    redirect(withError("/robots/new", error));
  }
  revalidatePath("/robots");
  redirect(`/robots/${robotId}`);
}

export async function updateRobotAction(
  robotId: string,
  formData: FormData,
): Promise<void> {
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
    redirect(withError(`/robots/${robotId}`, error));
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?saved=1`);
}

export async function deleteRobotAction(robotId: string): Promise<void> {
  const { token } = await requireUser();
  try {
    await deleteRobot(token, robotId);
  } catch (error) {
    redirect(withError(`/robots/${robotId}`, error));
  }
  revalidatePath("/robots");
  redirect("/robots?deleted=1");
}

export async function createVersionAction(
  robotId: string,
  formData: FormData,
): Promise<void> {
  const { token } = await requireUser();
  try {
    const upload = new FormData();
    upload.set("file", jarFile(formData));
    upload.set("activate", formData.get("activate") ? "true" : "false");
    await createVersion(token, robotId, upload);
  } catch (error) {
    redirect(withError(`/robots/${robotId}`, error));
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?saved=1`);
}

export async function activateVersionAction(
  robotId: string,
  versionId: string,
): Promise<void> {
  const { token } = await requireUser();
  try {
    await activateVersion(token, robotId, versionId);
  } catch (error) {
    redirect(withError(`/robots/${robotId}`, error));
  }
  revalidatePath("/robots");
  revalidatePath(`/robots/${robotId}`);
  redirect(`/robots/${robotId}?saved=1`);
}
