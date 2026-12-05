import Link from "next/link";
import type { ReactNode } from "react";

export function EmptyState({
  title,
  children,
  actionHref,
  actionLabel,
}: {
  title: string;
  children?: ReactNode;
  actionHref?: string;
  actionLabel?: string;
}) {
  return (
    <div className="page-state empty-state">
      <p className="empty-state-title">
        <strong>{title}</strong>
      </p>
      {children ? <p className="muted">{children}</p> : null}
      {actionHref && actionLabel ? (
        <p>
          <Link className="button secondary" href={actionHref}>
            {actionLabel}
          </Link>
        </p>
      ) : null}
    </div>
  );
}

export function ErrorState({
  title,
  children,
  actionHref = "/",
  actionLabel = "Try again",
}: {
  title: string;
  children?: ReactNode;
  actionHref?: string;
  actionLabel?: string;
}) {
  return (
    <section className="card page-state" role="alert">
      <p className="alert error">
        <strong>{title}</strong>
      </p>
      {children ? <p className="muted">{children}</p> : null}
      <p>
        <Link className="button secondary" href={actionHref}>
          {actionLabel}
        </Link>
      </p>
    </section>
  );
}
