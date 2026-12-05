import type { Metadata } from "next";
import Link from "next/link";
import type { ReactNode } from "react";

import { SiteNav } from "@/components/SiteNav";
import { getCurrentUser } from "@/lib/session";

import "./globals.css";

export const metadata: Metadata = {
  title: {
    default: "Robocode Championship",
    template: "%s | Robocode Championship",
  },
  description: "Upload robot jars and compete in public and private ladders.",
};

export default async function RootLayout({ children }: { children: ReactNode }) {
  const user = await getCurrentUser().catch(() => null);

  return (
    <html lang="en">
      <body>
        <a className="skip-link" href="#main">
          Skip to content
        </a>
        <header className="site-header">
          <Link className="brand" href="/">
            Robocode Championship
          </Link>
          <SiteNav
            user={
              user ? { username: user.username, role: user.role } : null
            }
          />
        </header>
        <main id="main" tabIndex={-1}>
          {children}
        </main>
      </body>
    </html>
  );
}
