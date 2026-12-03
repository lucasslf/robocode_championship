import type { Metadata } from "next";
import Link from "next/link";
import type { ReactNode } from "react";

import { getCurrentUser } from "@/lib/session";

import { logoutAction } from "./actions";
import "./globals.css";

export const metadata: Metadata = {
  title: "Robocode Championship",
  description: "Upload robot jars and compete in ladders and tournaments.",
};

export default async function RootLayout({ children }: { children: ReactNode }) {
  const user = await getCurrentUser().catch(() => null);

  return (
    <html lang="en">
      <body>
        <header className="site-header">
          <Link className="brand" href="/">
            Robocode Championship
          </Link>
          <nav>
            <Link href="/" title="Continuous public ladder standings">Standings</Link>
            <Link href="/championships" title="Public championship records and results">Championships</Link>
            <Link href="/tournaments" title="Run-once events with a declared winner">Tournaments</Link>
            <Link href="/help" title="How ladders, tournaments, robots, and standings work">
              Help
            </Link>
            {user ? (
              <>
                <Link href="/robots" title="Upload and manage your robot jars and versions">My robots</Link>
                <Link href="/ladders" title="Private, finite comparisons only participants can see">My ladders</Link>
                {user.role === "admin" ? (
                  <Link href="/admin">Admin</Link>
                ) : null}
                <span className="muted">
                  {user.username} ({user.role})
                </span>
                <form action={logoutAction}>
                  <button className="button secondary" type="submit">
                    Log out
                  </button>
                </form>
              </>
            ) : (
              <>
                <Link href="/login">Log in</Link>
                <Link href="/register">Register</Link>
              </>
            )}
          </nav>
        </header>
        <main>{children}</main>
      </body>
    </html>
  );
}
