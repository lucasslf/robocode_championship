/**
 * Small dot tagging an AI-built robot on mixed ladder surfaces
 * (mega standings, mixed private ladders, battle rows). The
 * bullet is decorative; title + aria-label carry the meaning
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
      <span aria-hidden="true">•</span>
    </span>
  );
}
