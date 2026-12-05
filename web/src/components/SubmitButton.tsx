"use client";

import { useFormStatus } from "react-dom";
import type { ReactNode } from "react";

/**
 * Submit button with a pending state. Disabled while its form's
 * server action is in flight, which also blocks double-submit.
 * Must be rendered inside the <form> it submits.
 */
export function SubmitButton({
  children,
  pendingLabel = "Working…",
  className = "button",
}: {
  children: ReactNode;
  pendingLabel?: string;
  className?: string;
}) {
  const { pending } = useFormStatus();
  return (
    <button
      aria-disabled={pending || undefined}
      className={className}
      disabled={pending}
      type="submit"
    >
      {pending ? pendingLabel : children}
    </button>
  );
}
