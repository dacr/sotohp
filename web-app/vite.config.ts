import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

// Served by the Scala API under /app, beside the classic UI (see ApiApp.scala, htmlStaticAssets). In development
// `npm run dev` forwards the API calls to a running sotohp, SOTOHP_URL chooses another one than the local one.
export default defineConfig({
  base: "/app/",
  plugins: [react()],
  build: { target: "es2022", chunkSizeWarningLimit: 700 },
  // the tests lay out thousands of days : slow on a machine busy building the rest
  test: { testTimeout: 60_000 },
  server: {
    proxy: { "/api": { target: process.env.SOTOHP_URL ?? "http://127.0.0.1:8080", changeOrigin: false } },
  },
});
