import Link from "next/link";

export default function NotFound() {
  return (
    <section className="card page-state">
      <h1>Page not found</h1>
      <p className="muted">
        That robot, ladder, battle, or page does not exist or is not visible
        to you.
      </p>
      <p className="row-actions">
        <Link className="button" href="/">
          Back to standings
        </Link>{" "}
        <Link className="button secondary" href="/help">
          Read help
        </Link>
      </p>
    </section>
  );
}
