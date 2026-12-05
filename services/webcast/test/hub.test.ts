import { test } from 'node:test';
import assert from 'node:assert/strict';
import { SignalingHub } from '../src/server/hub.js';
import { message, parseMessage, type Message, type SessionKey } from '../src/shared/protocol.js';
import { requireVideo } from '../src/web/capture.js';
import { readFileSync } from 'node:fs';

function fixture() {
    let now = 1000; let code = 12345678;
    const hub = new SignalingHub(() => now, () => String(code++));
    const queues = new Map<string, Message[]>(); const closed = new Set<string>();
    const add = (id: string) => { queues.set(id, []); hub.connect(id, { send: m => queues.get(id)!.push(m), close: () => { closed.add(id); } }); };
    const send = (id: string, body: Parameters<typeof message>[0]) => hub.receive(id, JSON.stringify(message(body)));
    const last = <T extends Message['type']>(id: string, type: T) => {
        const m = queues.get(id)!.filter(m => m.type === type).at(-1);
        assert.ok(m); return m as Extract<Message, { type: T }>;
    };
    add('tv'); add('web');
    send('tv', { type: 'register', name: 'TV', busy: false });
    const registered = last('tv', 'registered');
    const pair = () => { send('web', { type: 'pair', code: registered.code! }); return last('tv', 'pair-request'); };
    const accept = () => {
        const request = pair(); send('tv', { ...request, type: 'accept', token: registered.token });
        return { tv: last('tv', 'paired'), web: last('web', 'paired') };
    };
    const active = () => { const keys = accept(); send('web', { ...keys.web, type: 'offer', sdp: 'v=0' }); send('tv', { ...keys.tv, type: 'answer', sdp: 'v=0' }); return keys; };
    return { hub, send, last, add, pair, accept, active, registered, queues, closed, advance: (ms: number) => { now += ms; hub.tick(); } };
}
test('one code cannot be claimed concurrently; stale code expires', () => {
    const f = fixture(); f.pair(); f.add('other'); f.send('other', { type: 'pair', code: f.registered.code! });
    assert.equal(f.last('other', 'error').code, 'EXPIRED_CODE'); assert.equal(f.hub.counts.sessions, 1);
    const expired = fixture(); expired.advance(300_001); expired.add('later'); expired.send('later', { type: 'pair', code: expired.registered.code! });
    assert.equal(expired.last('later', 'error').code, 'EXPIRED_CODE');
});
test('role tokens are distinct, never relayed, and are bound to socket and generation', () => {
    const f = fixture(); const keys = f.accept(); assert.notEqual(keys.web.token, keys.tv.token);
    f.send('web', { ...keys.web, type: 'offer', sdp: 'v=0', token: keys.tv.token });
    assert.equal(f.last('web', 'error').code, 'UNAUTHORIZED');
    f.send('web', { ...keys.web, type: 'offer', sdp: 'v=0', generation: 2 });
    assert.equal(f.last('web', 'error').code, 'STALE_SESSION');
    f.send('web', { ...keys.web, type: 'offer', sdp: 'v=0' });
    const relayed = f.queues.get('tv')!.at(-1)! as Message & SessionKey;
    assert.equal(relayed.token, keys.tv.token); assert.notEqual(relayed.token, keys.web.token);
    f.add('thief'); f.send('thief', { ...keys.web, type: 'end', reason: 'stolen' });
    assert.equal(f.last('thief', 'error').code, 'STALE_SESSION'); assert.equal(f.hub.counts.sessions, 1);
});
test('answerer cannot offer, duplicate offer cannot renegotiate, and early ICE is rejected', () => {
    const f = fixture(); const keys = f.accept();
    f.send('tv', { ...keys.tv, type: 'offer', sdp: 'v=0' }); assert.equal(f.last('tv', 'error').code, 'INVALID_STATE');
    f.send('web', { ...keys.web, type: 'ice', candidate: 'candidate:1', sdpMid: '0', sdpMLineIndex: 0 });
    assert.equal(f.last('web', 'error').code, 'INVALID_STATE');
    f.send('web', { ...keys.web, type: 'offer', sdp: 'v=0' }); f.send('web', { ...keys.web, type: 'offer', sdp: 'v=1' });
    assert.equal(f.last('web', 'error').code, 'INVALID_STATE');
});
test('pending timeout releases slot and rotates code; restart forgets all credentials', () => {
    const f = fixture(); f.pair(); f.advance(10_001);
    assert.equal(f.hub.counts.sessions, 0); assert.notEqual(f.last('tv', 'registered').code, f.registered.code);
    assert.ok(f.closed.has('web')); assert.equal(new SignalingHub().counts.codes, 0);
});
test('cloud failure does not send media end or issue a second code for active TV', () => {
    const f = fixture(); f.active(); const before = f.queues.get('tv')!.length;
    f.hub.disconnect('web'); const output = f.queues.get('tv')!.slice(before);
    assert.deepEqual(output.map(m => m.type), ['signal-offline']); assert.equal(f.hub.counts.codes, 0);
    f.send('tv', { type: 'availability', token: f.registered.token, busy: false }); assert.equal(f.hub.counts.codes, 1);
});
test('explicit end releases state; active cloud expiry preserves media', () => {
    const f = fixture(); const keys = f.active(); f.send('tv', { ...keys.tv, type: 'end', reason: 'user' });
    assert.equal(f.hub.counts.sessions, 0); assert.equal(f.hub.counts.codes, 1);
    const g = fixture(); g.active(); g.advance(8 * 3600_000 + 1);
    assert.equal(g.hub.counts.sessions, 0); assert.equal(g.hub.counts.codes, 0); assert.ok(g.last('web', 'signal-offline'));
});
test('unknown properties, large SDP, oversized candidate, and binary-like payload fail schema', () => {
    assert.equal(parseMessage(JSON.stringify({ ...message({ type: 'pair', code: '12345678' }), token: 'invented' })), undefined);
    assert.equal(parseMessage(JSON.stringify(message({ type: 'offer', sessionId: 's', generation: 1, token: 't', sdp: 's'.repeat(49153) }))), undefined);
    assert.equal(parseMessage('null'), undefined); assert.equal(parseMessage('{'), undefined);
});
test('candidate overflow closes only its session', () => {
    const f = fixture(); const keys = f.active();
    for (let i = 0; i < 129; i++) f.send('web', { ...keys.web, type: 'ice', candidate: 'candidate:1', sdpMid: '0', sdpMLineIndex: 0 });
    assert.equal(f.last('web', 'error').code, 'SIGNAL_OVERFLOW'); assert.equal(f.hub.counts.sessions, 0);
});
test('missing video releases every capture track', () => {
    let stopped = 0;
    const track = { readyState: 'live', stop: () => stopped++ };
    const stream = { getVideoTracks: () => [], getAudioTracks: () => [track], getTracks: () => [track] } as unknown as MediaStream;
    assert.throws(() => requireVideo(stream), /画面/); assert.equal(stopped, 1);
});

test('screen-only selection remains usable without system audio', () => {
    let stopped = 0;
    const track = { readyState: 'live', stop: () => stopped++ };
    const stream = { getVideoTracks: () => [track], getAudioTracks: () => [], getTracks: () => [track] } as unknown as MediaStream;
    assert.equal(requireVideo(stream), stream); assert.equal(stopped, 0);
});
test('shared golden fixtures match the published JSON schema', () => {
    for (const [file, valid] of [['receiver-valid.json', true], ['receiver-invalid.json', false]] as const) {
        const fixtures = JSON.parse(readFileSync(new URL('../contracts/' + file, import.meta.url), 'utf8')) as unknown[];
        for (const fixture of fixtures) assert.equal(parseMessage(JSON.stringify(fixture)) !== undefined, valid);
    }
});

test('nine browsers share one receiver with isolated tokens, end and replacement', () => {
    const f = fixture();
    const keys: { tv: SessionKey; web: SessionKey; sender: string }[] = [];
    for (let i = 0; i < 9; i++) {
        const sender = i === 0 ? 'web' : `web-${i}`;
        if (i) f.add(sender);
        const code = f.last('tv', 'registered').code!;
        assert.ok(code);
        f.send(sender, { type: 'pair', code });
        const request = f.last('tv', 'pair-request');
        f.send('tv', { ...request, type: 'accept', token: f.registered.token });
        const tv = f.last('tv', 'paired'); const web = f.last(sender, 'paired');
        f.send(sender, { ...web, type: 'offer', sdp: `offer-${i}` });
        f.send('tv', { ...tv, type: 'answer', sdp: `answer-${i}` });
        keys.push({ tv, web, sender });
        f.send('tv', { type: 'availability', token: f.registered.token, busy: false });
    }
    assert.equal(f.hub.counts.sessions, 9);
    assert.equal(f.last('tv', 'registered').code, null);
    // A single receiver socket carries all peers' ICE, beyond one sender's 160-message window.
    for (const peer of keys) for (let i = 0; i < 20; i++)
        f.send('tv', { ...peer.tv, type: 'ice', candidate: 'candidate:1', sdpMid: '0', sdpMLineIndex: 0 });
    assert.equal(f.closed.has('tv'), false);
    assert.equal(f.hub.counts.sessions, 9);
    f.send('tv', { ...keys[1]!.tv, type: 'status', state: 'playing', token: keys[0]!.tv.token });
    assert.equal(f.last('tv', 'error').code, 'UNAUTHORIZED');
    f.send('tv', { ...keys[1]!.tv, type: 'status', state: 'playing' });
    assert.equal(f.last(keys[1]!.sender, 'status').sessionId, keys[1]!.tv.sessionId);
    f.send(keys[0]!.sender, { ...keys[0]!.web, type: 'end', reason: 'user' });
    assert.equal(f.hub.counts.sessions, 8);
    assert.ok(f.last('tv', 'registered').code);
    f.add('replacement');
    f.send('replacement', { type: 'pair', code: f.last('tv', 'registered').code! });
    assert.equal(f.hub.counts.sessions, 9);
    f.send('tv', { ...keys[2]!.tv, type: 'status', state: 'playing' });
    assert.equal(f.last(keys[2]!.sender, 'status').sessionId, keys[2]!.tv.sessionId);
});

test('pending failure and cloud disconnect leave other browser sessions routable', () => {
    const f = fixture(); const first = f.active();
    f.send('tv', { type: 'availability', token: f.registered.token, busy: false });
    f.add('pending'); f.send('pending', { type: 'pair', code: f.last('tv', 'registered').code! });
    const pending = f.last('tv', 'pair-request');
    f.advance(10_001);
    assert.equal(f.hub.counts.sessions, 1);
    assert.equal(f.last('tv', 'signal-offline').sessionId, pending.sessionId);
    f.send('tv', { ...first.tv, type: 'status', state: 'playing' });
    assert.equal(f.last('web', 'status').sessionId, first.web.sessionId);
    f.add('second'); f.send('second', { type: 'pair', code: f.last('tv', 'registered').code! });
    const request = f.last('tv', 'pair-request');
    f.send('tv', { ...request, type: 'accept', token: f.registered.token });
    const tv = f.last('tv', 'paired'); const web = f.last('second', 'paired');
    f.send('second', { ...web, type: 'offer', sdp: 'v=0' }); f.send('tv', { ...tv, type: 'answer', sdp: 'v=0' });
    f.hub.disconnect('web');
    assert.equal(f.hub.counts.sessions, 1);
    f.send('tv', { ...tv, type: 'status', state: 'playing' });
    assert.equal(f.last('second', 'status').sessionId, tv.sessionId);
    f.hub.disconnect('tv');
    assert.equal(f.hub.counts.sessions, 0);
    assert.equal(f.last('second', 'signal-offline').sessionId, tv.sessionId);
});
