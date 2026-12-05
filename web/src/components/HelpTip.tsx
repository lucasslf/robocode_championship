"use client";

import { useEffect, useId, useRef, useState } from "react";

/**
 * Help popover as a real button: works with touch and keyboard
 * (Enter/Space toggles, Escape closes), not just hover. Render it
 * outside any <label> so activating it can never trigger the
 * labelled control; preventDefault/stopPropagation are belt and
 * braces for any remaining in-label placements (e.g. <legend>).
 */
export function HelpTip({
  text,
  label = "Help",
}: {
  text: string;
  label?: string;
}) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const buttonRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setOpen(false);
        buttonRef.current?.focus();
      }
    };
    document.addEventListener("keydown", onKeyDown);
    return () => document.removeEventListener("keydown", onKeyDown);
  }, [open]);

  return (
    <span className="help-tip-wrap">
      <button
        aria-describedby={open ? id : undefined}
        aria-expanded={open}
        aria-label={`${label} help`}
        className="help-tip"
        onBlur={() => setOpen(false)}
        onClick={(event) => {
          event.preventDefault();
          event.stopPropagation();
          setOpen((current) => !current);
        }}
        ref={buttonRef}
        type="button"
      >
        ?
      </button>
      {open ? (
        <span className="help-popover" id={id} role="note">
          {text}
        </span>
      ) : null}
    </span>
  );
}
