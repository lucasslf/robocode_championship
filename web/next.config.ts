import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  // Small self-contained server bundle for the Docker image.
  output: "standalone",
  // Static security headers (issue #99); framing denied. The
  // Content-Security-Policy is NOT here: it is nonce-based per
  // request (issue #249) and set by src/proxy.ts, since headers()
  // cannot generate nonces.
  async headers() {
    return [{
      source: "/:path*",
      headers: [
        { key: "X-Content-Type-Options", value: "nosniff" },
        { key: "X-Frame-Options", value: "DENY" },
        { key: "Referrer-Policy", value: "no-referrer" },
      ],
    }];
  },
};

export default nextConfig;
