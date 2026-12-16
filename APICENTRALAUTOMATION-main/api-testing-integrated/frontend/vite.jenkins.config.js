import { defineConfig } from "vite";

const JENKINS_URL = "http://192.168.3.173:8082";
const PROXY_URL = "http://127.0.0.1:3003";
const PORTAL_URL = "http://localhost:3001";

function allowEmbedding(originalCsp) {
  const policy = Array.isArray(originalCsp)
    ? originalCsp.join("; ")
    : typeof originalCsp === "string"
      ? originalCsp
      : "";

  return [
    ...policy
      .split(";")
      .map((part) => part.trim())
      .filter(Boolean)
      .filter((part) => !/^frame-ancestors(?:\s|$)/i.test(part)),
    `frame-ancestors ${PORTAL_URL}`,
  ].join("; ");
}

export default defineConfig({
  server: {
    host: "127.0.0.1",
    port: 3003,
    strictPort: true,

    proxy: {
      "/": {
        target: JENKINS_URL,
        changeOrigin: true,
        ws: true,
        cookieDomainRewrite: "",

        configure(proxy) {
          proxy.on("proxyRes", (res, req) => {
            const contentType = String(
              res.headers["content-type"] || "",
            ).toLowerCase();

            if (contentType.includes("text/html")) {
              delete res.headers["x-frame-options"];

              res.headers["content-security-policy"] = allowEmbedding(
                res.headers["content-security-policy"],
              );
            }

            const location = res.headers.location;

            if (typeof location === "string") {
              try {
                const redirect = new URL(location, JENKINS_URL);

                if (redirect.origin === new URL(JENKINS_URL).origin) {
                  res.headers.location =
                    PROXY_URL +
                    redirect.pathname +
                    redirect.search +
                    redirect.hash;
                }
              } catch {
                // Preserve unexpected redirects.
              }
            }

            console.log("[Jenkins Proxy]", req.method, req.url, res.statusCode);
          });

          proxy.on("error", (error, req) => {
            console.error("[Jenkins Proxy Error]", req.url, error.message);
          });
        },
      },
    },
  },
});
