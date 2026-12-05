/**
 * Voluntary donations card for the ladder page. Rendered only when
 * DONATIONS_URL is configured (see lib/donations.ts); with no URL
 * it renders nothing, so the placeholder stays invisible until a
 * donation provider is chosen.
 */
export function DonationsCard({ url }: { url: string | null }) {
  if (!url) return null;
  return (
    <section aria-labelledby="donations-heading" className="card">
      <h2 id="donations-heading">Support the ladders</h2>
      <p>
        The ladders are free to play. If you would like to help cover
        the hosting and maintenance costs of keeping them running, you
        can make a voluntary donation.
      </p>
      <p className="muted">
        Donations go only toward hosting and maintenance. They buy no
        competitive advantage and have no effect on standings,
        pairings, promotion, or battle outcomes.
      </p>
      <p>
        <a className="button" href={url} rel="noopener noreferrer">
          Donate
        </a>
      </p>
    </section>
  );
}
