"use client";

import Link from "next/link";
import { usePathname } from "next/navigation";

import { logoutAction } from "@/app/actions";

import { SubmitButton } from "./SubmitButton";

type NavUser = { username: string; role: string } | null;

export function SiteNav({ user }: { user: NavUser }) {
  const pathname = usePathname() ?? "/";
  const current = (href: string) =>
    href === "/"
      ? pathname === "/"
      : pathname === href || pathname.startsWith(`${href}/`);

  const link = (href: string, label: string) => (
    <Link
      aria-current={current(href) ? "page" : undefined}
      className={current(href) ? "nav-link current" : "nav-link"}
      href={href}
    >
      {label}
    </Link>
  );

  return (
    <nav aria-label="Primary">
      {link("/", "Standings")}
      {link("/help", "Help")}
      {user ? (
        <>
          {link("/robots", "My robots")}
          {link("/ladders", "My ladders")}
          {link("/account", "Account")}
          {user.role === "admin" ? link("/admin", "Admin") : null}
          <span className="muted nav-user">
            {user.username} ({user.role})
          </span>
          <form action={logoutAction}>
            <SubmitButton className="button secondary" pendingLabel="Logging out…">
              Log out
            </SubmitButton>
          </form>
        </>
      ) : (
        <>
          {link("/login", "Log in")}
          {link("/register", "Register")}
        </>
      )}
    </nav>
  );
}
