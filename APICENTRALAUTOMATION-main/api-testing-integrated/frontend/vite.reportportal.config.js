import { defineConfig } from "vite";

// Dedicated local reverse proxy. It is accessed ONLY by the iframe.
// The browser's parent tab stays at http://localhost:3001/reportportal.
const RP_UPSTREAM = "http://192.168.3.173:8085";
const RP_PROXY_ORIGIN = "http://localhost:3002";
const ALLOWED_PORTAL_ORIGIN = "http://localhost:3001";
const upstreamOrigin = new URL(RP_UPSTREAM).origin;

function allowPortalToEmbed(originalCsp) {
  // Preserve ReportPortal's CSP rules other than frame-ancestors.
  const policy = Array.isArray(originalCsp)
    ? originalCsp.join("; ")
    : typeof originalCsp === "string"
      ? originalCsp
      : "";

  const directives = policy
    .split(";")
    .map((part) => part.trim())
    .filter(Boolean)
    .filter((part) => !/^frame-ancestors(?:\s|$)/i.test(part));

  directives.push(`frame-ancestors 'self' ${ALLOWED_PORTAL_ORIGIN}`);
  return directives.join("; ");
}

export default defineConfig({
  server: {
    host: "127.0.0.1", // Only accept connections from this computer.
    port: 3002,
    strictPort: true,
    proxy: {
      // Forward ALL ReportPortal requests (UI, JS, CSS, auth, API, jobs,
      // root redirects and possible unprefixed asset URLs) upstream.
      // This is safe from Spring Boot path collisions because it runs
      // on a DIFFERENT localhost port from the application.
      "/": {
        target: RP_UPSTREAM,
        changeOrigin: true,
        ws: true,
        cookieDomainRewrite: "", // Host-only cookies for localhost.
        configure(proxy) {
          proxy.on("proxyRes", (response, request) => {
            const path = (request.url || "").split("?")[0];
            const headers = response.headers;

            // Only locally relax upstream frame protection for UI/auth
            // HTML responses. Restrict allowed parent to localhost:3001.
            if (/^\/(?:ui|uat)(?:\/|$)/.test(path)) {
              delete headers["x-frame-options"];
              headers["content-security-policy"] = allowPortalToEmbed(
                headers["content-security-policy"]
              );
            }

            // Prevent ReportPortal redirects from bypassing the proxy.
            const location = headers.location;
            if (typeof location === "string") {
              try {
                const redirect = new URL(location, RP_UPSTREAM);
                if (redirect.origin === upstreamOrigin) {
                  headers.location = `${RP_PROXY_ORIGIN}${redirect.pathname}${redirect.search}${redirect.hash}`;
                }
              } catch {
                // Leave malformed or non-HTTP redirect values untouched.
              }
            }

            console.log(
              `[ReportPortal proxy] ${request.method} ${path} -> ${response.statusCode}`
            );
          });

          proxy.on("error", (error, request) => {
            console.error(
              `[ReportPortal proxy ERROR] ${request.url}: ${error.message}`
            );
          });
        },
      },
    },
  },
});
