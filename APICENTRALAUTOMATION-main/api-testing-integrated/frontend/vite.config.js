import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// Main QA automation frontend. Keep all of its existing Spring Boot
// proxy rules here. Do NOT proxy ReportPortal paths through this port.
export default defineConfig({
  plugins: [react()],
  server: {
    host: true,
    port: 3001,
    strictPort: true,
    // If you had Spring Boot proxy routes before adding ReportPortal,
    // restore them here (do not point them at 192.168.3.173:8085).
  },
});
