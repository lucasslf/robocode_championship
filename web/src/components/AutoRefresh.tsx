"use client";

import { useEffect } from "react";
import { useRouter } from "next/navigation";

/** Poll the current page while server-side work is in flight
 * (private ladder validating/running, issue #161 UX 7). */
export function AutoRefresh({ intervalMs = 5000 }: { intervalMs?: number }) {
  const router = useRouter();
  useEffect(() => {
    const timer = window.setInterval(() => router.refresh(), intervalMs);
    return () => window.clearInterval(timer);
  }, [intervalMs, router]);
  return null;
}
