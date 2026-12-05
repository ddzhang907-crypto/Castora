import test from 'node:test';
import assert from 'node:assert/strict';
import { QualityPolicy, SenderStats, type SenderSample } from '../src/web/adaptation.js';
import { SenderController } from '../src/web/sender-controller.js';

const sample = (at: number, changes: Partial<SenderSample> = {}): SenderSample => ({ at, bitrateBps: 1_000_000,
    sendQueueMs: 5, encodeMs: 2, availableOutgoingBitrate: 10_000_000, rttMs: 5, lossFraction: 0,
    width: 1280, height: 720, fps: 30, limitation: 'none', ...changes });
const report = (time: number, factor: number, extra: Record<string, unknown> = {}): RTCStatsReport => new Map([
    ['v', { id: 'v', type: 'outbound-rtp', kind: 'video', timestamp: time, transportId: 't', remoteId: 'r',
        packetsSent: factor * 100, bytesSent: factor * 100_000, totalPacketSendDelay: factor * 2,
        totalEncodeTime: factor * 0.06, framesEncoded: factor * 30, frameWidth: 1280, frameHeight: 720, ...extra }],
    ['t', { id: 't', type: 'transport', timestamp: time, selectedCandidatePairId: 'p' }],
    ['p', { id: 'p', type: 'candidate-pair', timestamp: time, availableOutgoingBitrate: 10_000_000, currentRoundTripTime: 0.01 }],
]) as unknown as RTCStatsReport;

test('drops one tier on sustained pressure, respects ceiling and floor', () => {
    const policy = new QualityPolicy(1080);
    assert.equal(policy.observe(sample(1000, { sendQueueMs: 80 })), undefined);
    const first = policy.observe(sample(2000, { sendQueueMs: 80 }))!;
    assert.deepEqual(first, { tier: 1, reason: 'network' }); policy.commit(first, 2000);
    assert.equal(policy.observe(sample(3000, { sendQueueMs: 80 })), undefined);
    const second = policy.observe(sample(4000, { sendQueueMs: 80 }))!;
    policy.commit(second, 4000); assert.equal(policy.tier, 2);
    for (let at = 5000; at <= 20_000; at += 1000) assert.equal(policy.observe(sample(at, { sendQueueMs: 80 })), undefined);
});
test('isolated congestion, static desktop and missing stats do not cause a tier change', () => {
    const policy = new QualityPolicy(720);
    policy.observe(sample(1000, { sendQueueMs: 80 }));
    assert.equal(policy.observe(sample(2000, { fps: 0 })), undefined);
    assert.equal(policy.observe(sample(3000, { sendQueueMs: 80 })), undefined);
    const missing = { sendQueueMs: null, encodeMs: null, availableOutgoingBitrate: null, fps: 0 };
    for (let at = 4000; at <= 20_000; at += 1000) assert.equal(policy.observe(sample(at, missing)), undefined);
    assert.equal(policy.tier, 1);
});
test('bandwidth reserves audio and encoder pressure lowers resolution', () => {
    for (const changes of [{ availableOutgoingBitrate: 2_000_000 }, { encodeMs: 30 }]) {
        const policy = new QualityPolicy(720); policy.observe(sample(1000, changes));
        assert.equal(policy.observe(sample(2000, changes))?.tier, 2);
    }
});
test('recovery probes after ten healthy samples; failed probe backs off thirty seconds', () => {
    const policy = new QualityPolicy(720); policy.commit({ tier: 2, reason: 'network' }, 0);
    for (let at = 1000; at < 10_000; at += 1000) assert.equal(policy.observe(sample(at)), undefined);
    const probe = policy.observe(sample(10_000))!; assert.deepEqual(probe, { tier: 1, reason: 'recovery' }); policy.commit(probe, 10_000);
    policy.observe(sample(11_000, { sendQueueMs: 80 }));
    const fallback = policy.observe(sample(12_000, { sendQueueMs: 80 }))!; policy.commit(fallback, 12_000);
    for (let at = 13_000; at < 42_000; at += 1000) assert.equal(policy.observe(sample(at)), undefined);
    assert.equal(policy.observe(sample(42_000))?.tier, 1);
});
test('background sampling gaps and cached timestamps reset accumulated evidence', () => {
    const policy = new QualityPolicy(720);
    policy.observe(sample(1000, { sendQueueMs: 80 }));
    assert.equal(policy.observe(sample(10_000, { sendQueueMs: 80 })), undefined);
    assert.equal(policy.observe(sample(10_000, { sendQueueMs: 80 })), undefined);
});
test('stats use counter deltas and selected transport, not lifetime averages or unavailable zeros', () => {
    const stats = new SenderStats();
    assert.equal(stats.sample(report(1000, 1), 1000).sendQueueMs, null);
    const value = stats.sample(report(2000, 2), 2000);
    assert.equal(value.sendQueueMs, 20); assert.equal(value.encodeMs, 2);
    assert.equal(value.bitrateBps, 800_000); assert.equal(value.fps, 30);
    assert.equal(value.availableOutgoingBitrate, 10_000_000); assert.equal(value.lossFraction, null);
    assert.equal(stats.sample(report(2000, 2), 3000).sendQueueMs, null);
    assert.equal(stats.sample(report(3000, 0), 4000).encodeMs, null);
    assert.equal(stats.sample(report(10_000, 4), 10_000).encodeMs, null);
});

function fixture(failParameters = false) {
    let alive = true; let reports = 0;
    const parameters: RTCRtpSendParameters[] = [];
    const states: unknown[] = [];
    const logs: unknown[] = [];
    const peer = { getStats: async () => report(++reports * 1000, reports) } as RTCPeerConnection;
    const sender = {
        track: { contentHint: '', getSettings: () => ({ width: 1728, height: 1080 }) },
        getParameters: () => ({ encodings: [{}], transactionId: String(parameters.length), degradationPreference: 'balanced' }),
        setParameters: async (value: RTCRtpSendParameters) => { parameters.push(value); if (failParameters) throw new Error('unsupported'); },
    } as unknown as RTCRtpSender;
    const controller = new SenderController(peer, sender, 720, () => alive, value => states.push(value), (kind, value) => logs.push({ kind, value }));
    return { controller, peer, sender, parameters, states, logs, retire: () => { alive = false; controller.stop(); } };
}
test('sets 720p ceiling with aspect-preserving scaling and retains base casting on unsupported parameters', async () => {
    const normal = fixture(); await normal.controller.tick(); normal.retire();
    assert.equal(normal.parameters[0]?.degradationPreference, 'maintain-resolution');
    assert.deepEqual(normal.parameters[0]?.encodings[0], { maxBitrate: 2_500_000, maxFramerate: 30, scaleResolutionDownBy: 1.5 });
    const unsupported = fixture(true); await unsupported.controller.tick(); await unsupported.controller.tick(); unsupported.retire();
    assert.equal(unsupported.parameters.length, 2); assert.equal(unsupported.states.length, 2);
    assert.equal((unsupported.states[0] as { adjustable: boolean }).adjustable, false);
});
test('preference fallback refetches parameters and keeps supported quality controls', async () => {
    const f = fixture();
    f.sender.setParameters = async value => { f.parameters.push(value); if (value.degradationPreference) throw new Error('unsupported preference'); };
    await f.controller.tick(); f.retire();
    assert.equal(f.parameters.length, 2); assert.equal(f.parameters[1]?.transactionId, '1');
    assert.equal(f.parameters[1]?.encodings[0]?.maxBitrate, 2_500_000);
    assert.equal((f.states[0] as { adjustable: boolean }).adjustable, true);
});
test('stop during stats prevents late publication and parameter mutation in a retired session', async () => {
    const f = fixture(); let resolve!: (report: RTCStatsReport) => void;
    f.peer.getStats = () => new Promise<RTCStatsReport>(r => { resolve = r; });
    const tick = f.controller.tick(); await new Promise(r => setImmediate(r));
    const count = f.parameters.length; f.retire(); resolve(report(1000, 1)); await tick;
    await f.controller.tick(); assert.equal(f.states.length, 0); assert.equal(f.parameters.length, count);
});
test('overlapping ticks cannot create overlapping parameter transactions', async () => {
    const f = fixture(); let release!: () => void;
    f.sender.setParameters = async value => { f.parameters.push(value); await new Promise<void>(r => { release = r; }); };
    const first = f.controller.tick(); await f.controller.tick(); assert.equal(f.parameters.length, 1);
    release(); await first; f.retire(); assert.equal(f.states.length, 1);
});
