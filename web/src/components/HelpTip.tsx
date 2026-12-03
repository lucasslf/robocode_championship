export function HelpTip({ text, label = "Help" }: { text: string; label?: string }) {
  return (
    <span
      aria-label={`${label}: ${text}`}
      className="help-tip"
      data-tooltip={text}
      role="note"
      tabIndex={0}
    >
      ?
    </span>
  );
}
