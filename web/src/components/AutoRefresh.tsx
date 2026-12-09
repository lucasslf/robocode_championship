"use client";

import { useEffect } from "react";
import { useRouter } from "next/navigation";

/** Poll the current page while server-side work is in flight
 * (private ladder validating/running, issue #161 UX 7).
 *
 * Pauses while the tab is hidden (issue #255): a hidden tab must
 * not keep re-rendering server components with uncached backend
 * fetches. On becoming visible again it refreshes immediately —
 * the page is stale by however long it was hidden — and resumes
 * the interval. */
export function AutoRefresh({ intervalMs = 5000 }: { intervalMs?: number }) {
  const router = useRouter();
  useEffect(() => {
    let timer: number | undefined;
    const stop = () => {
      if (timer !== undefined) {
        window.clearInterval(timer);
        timer = undefined;
      }
    };
    const start = () => {
      stop();
      if (!document.hidden) {
        timer = window.setInterval(() => router.refresh(), intervalMs);
      }
    };
    const onVisibilityChange = () => {
      if (document.hidden) {
        stop();
      } else {
        router.refresh();
        start();
      }
    };
    start();
    document.addEventListener("visibilitychange", onVisibilityChange);
    return () => {
      stop();
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }, [intervalMs, router]);
  return null;
}
