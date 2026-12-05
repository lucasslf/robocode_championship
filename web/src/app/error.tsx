"use client";

import Link from "next/link";

export default function ErrorPage({ reset }: { reset: () => void }) {
  return (
    <section className="card page-state" role="alert">
      <h1>Something went wrong</h1>
      <p className="muted">
        This page could not be loaded. Retry, or return to the standings.
      </p>
      <p className="row-actions">
        <button className="button" onClick={reset} type="button">
          Try again
        </button>{" "}
        <Link className="button secondary" href="/">
          Back to standings
        </Link>
      </p>
    </section>
  );
}
