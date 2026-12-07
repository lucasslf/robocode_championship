"use client";

import { useActionState, useId, useState } from "react";

import { updateAuthorMarkdownAction } from "@/app/actions";
import type { AuthorMarkdownFormState } from "@/lib/form-state";
import { MAX_AUTHOR_MARKDOWN_CHARS } from "@/lib/markdown";

import { FormError } from "./FormError";
import { Markdown } from "./Markdown";
import { SubmitButton } from "./SubmitButton";

export function AuthorMarkdownForm({
  robotId,
  initialMarkdown,
}: {
  robotId: string;
  initialMarkdown: string;
}) {
  const [state, formAction] = useActionState<
    AuthorMarkdownFormState,
    FormData
  >(updateAuthorMarkdownAction.bind(null, robotId), {});
  const [markdown, setMarkdown] = useState(
    state.authorMarkdown ?? initialMarkdown,
  );
  const fieldId = useId();
  const hintId = useId();
  return (
    <form action={formAction} className="stack">
      <FormError error={state.error} />
      <div className="field">
        <label htmlFor={fieldId}>About this robot (markdown)</label>
        <textarea
          aria-describedby={hintId}
          className="markdown-editor"
          id={fieldId}
          maxLength={MAX_AUTHOR_MARKDOWN_CHARS}
          name="author_markdown"
          onChange={(event) => setMarkdown(event.target.value)}
          placeholder={
            "# My robot\n\nHow it moves, how it aims, version history…"
          }
          rows={12}
          value={markdown}
        />
        <span className="muted field-hint" id={hintId}>
          Markdown, up to {MAX_AUTHOR_MARKDOWN_CHARS.toLocaleString()}{" "}
          characters ({markdown.length.toLocaleString()} used). Raw HTML
          is shown as text; links must be http, https, or mailto. Leave
          empty to remove the page.
        </span>
      </div>
      {markdown.trim() ? (
        <div>
          <h3>Preview</h3>
          <Markdown source={markdown} />
        </div>
      ) : null}
      <SubmitButton className="button" pendingLabel="Saving…">
        Save author page
      </SubmitButton>
    </form>
  );
}
