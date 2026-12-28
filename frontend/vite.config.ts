import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

// The browser sees one address for the portal and Core, as behind the production edge, so that the
// session cookie and the CSRF check work unchanged. Host is passed on as it is.
const server = {
  host: "127.0.0.1",
  port: 5173,
  strictPort: true,
  proxy: {
    "/api": { target: "http://127.0.0.1:8080", changeOrigin: false },
    // Where `make local` takes files (evidence-collection, local_service); on AWS they go to S3.
    "/local-upload": { target: "http://127.0.0.1:8085", changeOrigin: false },
  },
};

export default defineConfig({
  plugins: [react()],
  server,
  preview: {
    ...server,
    // The production content rules (ADR-0029), so that a violation shows on the first local run.
    headers: {
      "Content-Security-Policy":
        "default-src 'self'; img-src 'self' data:; connect-src 'self'; script-src 'self'; object-src 'none';" +
        " base-uri 'none'; frame-ancestors 'none'; require-trusted-types-for 'script'",
      "Referrer-Policy": "no-referrer",
      "X-Content-Type-Options": "nosniff",
    },
  },
  test: {
    environment: "jsdom",
    globals: true,
  },
});
