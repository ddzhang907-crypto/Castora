import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createApp } from '../src/server/app.js';
import { SIGNAL_PATH, message, parseMessage } from '../src/shared/protocol.js';

test('health is anonymous; untrusted browser origins cannot open signaling', async () => {
    const app = await createApp('https://cast.example.com');
    try {
        assert.equal((await app.inject('/api/webcast/v1/health')).statusCode, 200);
        await assert.rejects(app.injectWS(SIGNAL_PATH, { headers: { origin: 'https://attacker.example' } }));
        const socket = await app.injectWS(SIGNAL_PATH, { headers: { origin: 'https://cast.example.com' } });
        const reply = new Promise<string>(resolve => socket.once('message', data => resolve(data.toString())));
        socket.send(JSON.stringify(message({ type: 'register', name: 'Fixture', busy: false })));
        assert.equal(parseMessage(await reply)?.type, 'registered'); socket.terminate();
    } finally { await app.close(); }
});
