import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// The console calls the API on the same origin; in dev, Vite proxies /v1 to the Spring Boot app.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/v1': { target: process.env.API_URL ?? 'http://localhost:8080', changeOrigin: true },
    },
  },
});
