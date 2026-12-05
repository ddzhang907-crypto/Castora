import { defineConfig } from 'vite';

export default defineConfig({
    build: { outDir: 'dist/web' },
    server: { proxy: { '/api/webcast/v1': { target: 'http://127.0.0.1:8080', ws: true } } },
});
