/**
 * Small robot icon tagging an AI-built robot on mixed ladder
 * surfaces (mega standings, mixed private ladders, battle rows).
 * The icon is decorative; title + aria-label carry the meaning
 * for hover and assistive tech. Callers decide visibility with
 * shouldShowAiMarkers so AI-only surfaces stay uncluttered.
 */
export function AiBuiltMarker({
  aiBuilt,
  show = true,
}: {
  aiBuilt: boolean | null | undefined;
  show?: boolean;
}) {
  if (!show || aiBuilt !== true) {
    return null;
  }
  return (
    <span
      aria-label="AI-built"
      className="ai-built-marker"
      role="img"
      title="AI-built"
    >
      <svg
        aria-hidden="true"
        focusable="false"
        viewBox="0 0 24 24"
        xmlns="http://www.w3.org/2000/svg"
      >
        <path
          d="M12 2v3M8.5 5h7M5 9a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V9Z"
          fill="none"
          stroke="currentColor"
          strokeLinecap="round"
          strokeLinejoin="round"
          strokeWidth="1.8"
        />
        <circle cx="12" cy="2" r="1" fill="currentColor" />
        <circle cx="9" cy="12" r="1.3" fill="currentColor" />
        <circle cx="15" cy="12" r="1.3" fill="currentColor" />
        <path
          d="M9.5 16h5M3 12v3M21 12v3"
          fill="none"
          stroke="currentColor"
          strokeLinecap="round"
          strokeWidth="1.8"
        />
      </svg>
    </span>
  );
}
