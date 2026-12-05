export default function Loading() {
  return (
    <section aria-busy="true" aria-live="polite" className="card page-state">
      <p>
        <strong>Loading…</strong>
      </p>
      <p className="muted">Fetching the latest ladder and robot data.</p>
    </section>
  );
}
