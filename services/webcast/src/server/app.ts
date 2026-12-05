import Fastify from 'fastify';
import websocket from '@fastify/websocket';
import serveStatic from '@fastify/static';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';
import { MAX_MESSAGE_BYTES, SIGNAL_PATH, message } from '../shared/protocol.js';
import { SignalingHub } from './hub.js';

export async function createApp(publicOrigin: string, hub = new SignalingHub()) {
    const origin = new URL(publicOrigin).origin;
    const app = Fastify({ logger: false, bodyLimit: MAX_MESSAGE_BYTES, trustProxy: false });
    await app.register(websocket, { options: { maxPayload: MAX_MESSAGE_BYTES, perMessageDeflate: false } });
    app.addHook('onSend', async (_request, reply) => {
        reply.header('X-Content-Type-Options', 'nosniff');
        reply.header('Referrer-Policy', 'no-referrer');
        reply.header('Permissions-Policy', 'microphone=(), camera=(), display-capture=(self)');
        reply.header('Content-Security-Policy', "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
    });
    const rates = new Map<string, { at: number; attempts: number; connections: number }>();
    const pulse = setInterval(() => {
        hub.tick();
        for (const [ip, r] of rates) if (!r.connections && Date.now() - r.at >= 60_000) rates.delete(ip);
    }, 1000);
    pulse.unref();
    app.addHook('onClose', async () => { clearInterval(pulse); });
    app.get('/api/webcast/v1/health', async () => ({ status: 'ok', version: 1 }));
    app.get(SIGNAL_PATH, {
        websocket: true,
        preValidation: async (request, reply) => {
            if (request.headers.origin && request.headers.origin !== origin) return reply.code(403).send({ error: 'ORIGIN' });
            let rate = rates.get(request.ip);
            if (!rate) {
                if (rates.size >= 2048) return reply.code(503).send({ error: 'BUSY' });
                rate = { at: Date.now(), attempts: 0, connections: 0 }; rates.set(request.ip, rate);
            }
            if (rate.connections >= 32) return reply.code(429).send({ error: 'RATE_LIMITED' });
        },
    }, (socket, request) => {
        const id = randomUUID();
        const rate = rates.get(request.ip)!;
        rate.connections++;
        let alive = true;
        const heartbeat = setInterval(() => {
            if (!alive) { socket.terminate(); return; }
            alive = false; socket.ping();
        }, 15_000);
        heartbeat.unref();
        socket.on('pong', () => { alive = true; });
        socket.on('error', () => socket.terminate());
        socket.on('close', () => { clearInterval(heartbeat); rate.connections--; hub.disconnect(id); });
        if (!hub.connect(id, {
            send: value => {
                if (socket.bufferedAmount > 262_144) socket.terminate();
                else if (socket.readyState === socket.OPEN) socket.send(JSON.stringify(value));
            },
            close: () => socket.close(1000),
        })) return;
        socket.on('message', (raw, binary) => {
            if (binary) { socket.close(1003); return; }
            const text = raw.toString();
            let pair = false;
            try { pair = JSON.parse(text)?.type === 'pair'; } catch { /* hub returns fixed error */ }
            if (pair) {
                if (Date.now() - rate.at >= 60_000) { rate.at = Date.now(); rate.attempts = 0; }
                if (++rate.attempts > 10) { socket.send(JSON.stringify(message({ type: 'error', code: 'RATE_LIMITED' }))); socket.close(1008); return; }
            }
            hub.receive(id, text);
        });
    });
    const root = fileURLToPath(new URL('../../web', import.meta.url));
    if (existsSync(root)) await app.register(serveStatic, { root });
    return app;
}
