import type { Metadata } from "next";
import Link from "next/link";
import type { ReactNode } from "react";

import { SiteNav } from "@/components/SiteNav";
import { supportContact } from "@/lib/api";
import { supportContactHref } from "@/lib/contact";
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
  const contact = await supportContact();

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
        <footer className="site-footer">
          <Link href="/help#claim-takedown">
            Legacy robot claim / takedown
          </Link>
          {contact ? (
            <>
              {" · "}
              <a href={supportContactHref(contact)}>{contact}</a>
            </>
          ) : null}
        </footer>
      </body>
    </html>
  );
}
