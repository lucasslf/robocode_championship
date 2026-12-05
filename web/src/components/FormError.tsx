"use client";

import { useEffect, useRef } from "react";

/**
 * Form error announced to assistive tech (role="alert") and focused
 * after a failed submit so keyboard/screen-reader users land on it
 * instead of hunting for what changed.
 */
export function FormError({
  error,
  focus = false,
  id,
}: {
  error?: string;
  focus?: boolean;
  id?: string;
}) {
  const ref = useRef<HTMLParagraphElement>(null);

  useEffect(() => {
    if (error && focus) ref.current?.focus();
  }, [error, focus]);

  if (!error) return null;
  return (
    <p className="alert error" id={id} ref={ref} role="alert" tabIndex={-1}>
      {error}
    </p>
  );
}
