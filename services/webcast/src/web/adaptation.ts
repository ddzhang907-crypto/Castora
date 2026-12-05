/** Application quality ceilings; WebRTC still owns pacing, congestion control and loss recovery. */
export const QUALITY_TIERS = [
    { height: 1080, maxBitrate: 5_000_000 },
    { height: 720, maxBitrate: 2_500_000 },
    { height: 540, maxBitrate: 1_200_000 },
] as const;
export const LOW_LATENCY_POLICY = {
    sampleMs: 1000, maxSampleGapMs: 2500, pressureSamples: 2, recoverySamples: 10,
    cooldownMs: 2000, failedProbeMs: 30_000, probeWindowMs: 10_000,
    sendQueueMs: 40, encodeMs: 25, bandwidthFraction: 0.8, audioReserveBps: 300_000,
} as const;

export interface SenderSample {
    at: number;
    bitrateBps: number | null;
    sendQueueMs: number | null;
    encodeMs: number | null;
    availableOutgoingBitrate: number | null;
    rttMs: number | null;
    lossFraction: number | null;
    width: number | null;
    height: number | null;
    fps: number | null;
    limitation: string | null;
}
export type Pressure = 'network' | 'encoder';
export interface QualityDecision { tier: number; reason: Pressure | 'recovery' }

/** Pure policy. A decision becomes current only after setParameters succeeds. */
export class QualityPolicy {
    readonly ceiling: number;
    tier: number;
    private bad = 0;
    private good = 0;
    private previousAt: number | undefined;
    private changedAt = -Infinity;
    private probeAt = -Infinity;
    private recoverAfter = -Infinity;
    constructor(height: 720 | 1080) { this.ceiling = height === 1080 ? 0 : 1; this.tier = this.ceiling; }

    pressure(sample: SenderSample): Pressure | undefined {
        const policy = LOW_LATENCY_POLICY;
        if (sample.sendQueueMs !== null && sample.sendQueueMs > policy.sendQueueMs ||
            sample.availableOutgoingBitrate !== null &&
            sample.availableOutgoingBitrate - policy.audioReserveBps < QUALITY_TIERS[this.tier]!.maxBitrate * policy.bandwidthFraction) return 'network';
        if (sample.encodeMs !== null && sample.encodeMs > policy.encodeMs) return 'encoder';
        return undefined;
    }

    observe(sample: SenderSample): QualityDecision | undefined {
        const policy = LOW_LATENCY_POLICY;
        if (this.previousAt !== undefined && (sample.at <= this.previousAt || sample.at - this.previousAt > policy.maxSampleGapMs)) {
            this.bad = 0; this.good = 0;
        }
        this.previousAt = sample.at;
        const pressure = this.pressure(sample);
        // Missing counters, static content and a throttled background tab are not proof of recovery.
        const observed = sample.sendQueueMs !== null && sample.encodeMs !== null;
        this.bad = pressure ? this.bad + 1 : 0;
        this.good = !pressure && observed ? this.good + 1 : 0;
        if (sample.at - this.changedAt < policy.cooldownMs) return;
        if (this.bad >= policy.pressureSamples && this.tier < QUALITY_TIERS.length - 1) return { tier: this.tier + 1, reason: pressure! };
        if (this.good >= policy.recoverySamples && this.tier > this.ceiling && sample.at >= this.recoverAfter) {
            return { tier: this.tier - 1, reason: 'recovery' };
        }
        return undefined;
    }

    commit(decision: QualityDecision, at: number): void {
        if (decision.reason === 'recovery') this.probeAt = at;
        else if (at - this.probeAt <= LOW_LATENCY_POLICY.probeWindowMs) this.recoverAfter = at + LOW_LATENCY_POLICY.failedProbeMs;
        this.tier = decision.tier; this.changedAt = at; this.bad = 0; this.good = 0;
    }
}

type Row = Record<string, unknown>;
const numeric = (value: unknown): number | null => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : null;

/** Per-report deltas, never lifetime averages. Old SSRCs disappear with the next report. */
export class SenderStats {
    private previous = new Map<string, Row>();
    sample(report: RTCStatsReport, at: number): SenderSample {
        const rows = [...report.values()] as Row[];
        const video = rows.find(r => r.type === 'outbound-rtp' && r.kind === 'video' && r.isRemote !== true);
        const transport = rows.find(r => r.id === video?.transportId);
        const pair = rows.find(r => r.id === transport?.selectedCandidatePairId && r.type === 'candidate-pair');
        const remote = rows.find(r => r.id === video?.remoteId && r.type === 'remote-inbound-rtp');
        const delta = (row: Row | undefined, field: string): number | null => {
            const old = row && this.previous.get(String(row.id));
            const now = numeric(row?.[field]); const before = numeric(old?.[field]);
            const timestamp = numeric(row?.timestamp); const previousTime = numeric(old?.timestamp);
            if (now === null || before === null || timestamp === null || previousTime === null ||
                timestamp <= previousTime || timestamp - previousTime > 5000 || now < before) return null;
            return now - before;
        };
        const average = (total: string, count: string): number | null => {
            const duration = delta(video, total); const emitted = delta(video, count);
            return duration !== null && emitted !== null && emitted > 0 ? duration * 1000 / emitted : null;
        };
        const elapsed = delta(video, 'timestamp'); const bytes = delta(video, 'bytesSent');
        const frames = delta(video, 'framesEncoded');
        const roundTrips = delta(remote, 'roundTripTimeMeasurements'); const roundTripTotal = delta(remote, 'totalRoundTripTime');
        const remoteFresh = delta(remote, 'timestamp') !== null;
        const pairFresh = delta(pair, 'timestamp') !== null;
        const sample: SenderSample = {
            at,
            bitrateBps: bytes !== null && elapsed !== null && elapsed > 0 ? bytes * 8000 / elapsed : null,
            sendQueueMs: average('totalPacketSendDelay', 'packetsSent'), encodeMs: average('totalEncodeTime', 'framesEncoded'),
            availableOutgoingBitrate: pairFresh ? numeric(pair?.availableOutgoingBitrate) : null,
            rttMs: roundTrips !== null && roundTripTotal !== null && roundTrips > 0 ? roundTripTotal * 1000 / roundTrips :
                pairFresh && numeric(pair?.currentRoundTripTime) !== null ? Number(pair!.currentRoundTripTime) * 1000 : null,
            lossFraction: remoteFresh ? numeric(remote?.fractionLost) : null,
            width: numeric(video?.frameWidth), height: numeric(video?.frameHeight),
            fps: frames !== null && elapsed !== null && elapsed > 0 ? frames * 1000 / elapsed : null,
            limitation: typeof video?.qualityLimitationReason === 'string' ? video.qualityLimitationReason : null,
        };
        this.previous = new Map(rows.map(row => [String(row.id), { ...row }]));
        return sample;
    }
}
