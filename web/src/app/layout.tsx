import type { Metadata, Viewport } from "next";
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
  openGraph: {
    title: "Robocode Championship",
    description:
      "Upload robot jars and compete in public and private ladders.",
    type: "website",
  },
};

export const viewport: Viewport = { themeColor: "#17202a" };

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
            <span aria-hidden="true" className="brand-mark">
              <svg
                fill="none"
                height="20"
                stroke="currentColor"
                strokeLinecap="round"
                strokeWidth="2"
                viewBox="0 0 24 24"
                width="20"
              >
                <rect height="9" rx="2" width="13" x="3" y="11" />
                <path d="M16 13.5h5" />
                <circle cx="9.5" cy="15.5" r="1.6" fill="currentColor" stroke="none" />
              </svg>
            </span>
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
          <span>Robocode Championship — robot tank ladders.</span>
          <span className="site-footer-links">
            <Link href="/">Standings</Link>
            <Link href="/help">Help</Link>
            <Link href="/help#claim-takedown">
              Legacy robot claim / takedown
            </Link>
            <a href="/llms.txt">For agents (llms.txt)</a>
            {contact ? (
              <a href={supportContactHref(contact)}>{contact}</a>
            ) : null}
          </span>
        </footer>
      </body>
    </html>
  );
}
