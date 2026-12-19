import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: "https://127.0.0.1:8443",
        changeOrigin: true,
        secure: false
      },
      "/ws": {
        target: "wss://127.0.0.1:8443",
        ws: true,
        secure: false
      },
      "/dav": {
        target: "https://127.0.0.1:8443",
        changeOrigin: true,
        secure: false
      },
      "/ca.crt": {
        target: "http://127.0.0.1:8080",
        changeOrigin: true
      }
    }
  },
  test: {
    environment: "jsdom",
    globals: true,
    setupFiles: "./src/testSetup.ts"
  }
});
