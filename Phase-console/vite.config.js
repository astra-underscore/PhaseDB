import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

// `base: "./"` makes the build use relative asset paths, so it works
// regardless of where Javalin mounts the static folder.
//
// The dev server proxy means `npm run dev` can talk to a real, already-
// running `--console` server (start it separately, e.g. on :8080) without
// needing any CORS configuration on the Java side. In the production build
// this proxy doesn't exist — the built files are served BY Javalin itself,
// same-origin, so CORS is a non-issue there too.
export default defineConfig({
  plugins: [react()],
  base: "./",
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: "http://localhost:8080",
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: "dist",
  },
});
