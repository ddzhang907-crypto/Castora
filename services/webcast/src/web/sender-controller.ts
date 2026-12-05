import { LOW_LATENCY_POLICY, QUALITY_TIERS, QualityPolicy, SenderStats, type SenderSample } from './adaptation.js';

export interface SenderState {
    sample: SenderSample;
    ceiling: number;
    tier: number;
    reason: 'network' | 'encoder' | 'recovery' | 'initial';
    adjustable: boolean;
}

/** One non-overlapping stats/parameters operation per session. stop() invalidates late callbacks. */
export class SenderController {
    private readonly policy: QualityPolicy;
    private readonly stats = new SenderStats();
    private timer: ReturnType<typeof setTimeout> | undefined;
    private stopped = false;
    private started = false;
    private busy = false;
    private initialized = false;
    private adjustable = true;
    private preferenceSupported = true;
    private reason: SenderState['reason'] = 'initial';
    constructor(private readonly peer: RTCPeerConnection, private readonly sender: RTCRtpSender,
        height: 720 | 1080, private readonly alive: () => boolean,
        private readonly publish: (state: SenderState) => void,
        private readonly log: (kind: string, value: unknown) => void = (kind, value) => console.debug(kind, JSON.stringify(value))) {
        this.policy = new QualityPolicy(height);
        try { if (sender.track) sender.track.contentHint = 'motion'; }
        catch { this.log('webcast-adaptation', { event: 'content-hint-unavailable' }); }
    }
    private valid(): boolean { return !this.stopped && this.alive(); }
    start(): void {
        if (this.started || !this.valid()) return;
        this.started = true;
        const loop = async () => {
            await this.tick();
            if (this.valid()) this.timer = setTimeout(() => void loop(), LOW_LATENCY_POLICY.sampleMs);
        };
        void loop();
    }
    stop(): void { this.stopped = true; clearTimeout(this.timer); }

    private async apply(tier: number): Promise<boolean> {
        const profile = QUALITY_TIERS[tier]!;
        // Refetch after every await: setParameters transactions cannot reuse a stale transactionId.
        const attempt = async (preference: boolean) => {
            if (!this.valid()) return;
            const parameters = this.sender.getParameters();
            if (parameters.encodings.length !== 1) throw new Error('single-encoding-required');
            const settings = this.sender.track?.getSettings();
            const height = settings?.height;
            if (!height || !settings?.width) throw new Error('capture-size-unavailable');
            const encoding = parameters.encodings[0]!;
            encoding.maxBitrate = profile.maxBitrate;
            encoding.maxFramerate = 30;
            encoding.scaleResolutionDownBy = Math.max(1, height / profile.height, settings.width / (profile.height * 16 / 9));
            // App tiers already own resolution. Native maintain-framerate would stack another
            // downscale on top (observed 540p -> 270p on Chrome); allow frame drops instead.
            if (preference) parameters.degradationPreference = 'maintain-resolution';
            else delete parameters.degradationPreference;
            await this.sender.setParameters(parameters);
        };
        try { await attempt(this.preferenceSupported); return this.valid(); }
        catch (failure) {
            if (!this.valid()) return false;
            if (this.preferenceSupported) {
                this.preferenceSupported = false;
                try { await attempt(false); return this.valid(); } catch (retry) { failure = retry; }
            }
            if (!this.valid()) return false;
            this.adjustable = false;
            this.log('webcast-adaptation', { event: 'parameters-unavailable', error: failure instanceof Error ? failure.name : 'unknown' });
            return false;
        }
    }

    async tick(): Promise<void> {
        if (!this.valid() || this.busy) return;
        this.busy = true;
        try {
            if (!this.initialized) { this.initialized = true; await this.apply(this.policy.tier); }
            if (!this.valid()) return;
            const report = await this.peer.getStats();
            if (!this.valid()) return;
            const sample = this.stats.sample(report, performance.now());
            const decision = this.adjustable ? this.policy.observe(sample) : undefined;
            if (decision && await this.apply(decision.tier) && this.valid()) {
                this.policy.commit(decision, sample.at); this.reason = decision.reason;
                this.log('webcast-adaptation', { ...decision, height: QUALITY_TIERS[decision.tier]!.height, at: sample.at });
            }
            if (!this.valid()) return;
            const state: SenderState = { sample, ceiling: this.policy.ceiling, tier: this.policy.tier, reason: this.reason, adjustable: this.adjustable };
            this.publish(state); this.log('webcast-stats', state);
        } catch (failure) {
            if (this.valid()) this.log('webcast-adaptation', { event: 'sample-unavailable', error: failure instanceof Error ? failure.name : 'unknown' });
        } finally { this.busy = false; }
    }
}
