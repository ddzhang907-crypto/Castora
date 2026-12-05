import { createApp } from './app.js';

const port = Number(process.env.PORT ?? 8080);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid PORT');
const origin = process.env.PUBLIC_ORIGIN ?? 'http://localhost:5173';
const url = new URL(origin);
if (url.protocol !== 'https:' && !['localhost', '127.0.0.1'].includes(url.hostname)) throw new Error('PUBLIC_ORIGIN requires HTTPS');
const app = await createApp(url.origin);
await app.listen({ host: process.env.HOST ?? '127.0.0.1', port });
console.log(`Webcast signaling listening on port ${port}`);
for (const signal of ['SIGTERM', 'SIGINT'] as const) process.once(signal, () => { void app.close(); });
