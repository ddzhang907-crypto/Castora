import { chromium } from '@playwright/test';
import assert from 'node:assert/strict';
import { mkdirSync, writeFileSync } from 'node:fs';

const origin = process.env.WEBCAST_TEST_ORIGIN ?? 'http://127.0.0.1:8080';
const realDesktop = process.env.WEBCAST_REAL_DESKTOP === '1';
const noAudio = process.argv.includes('--no-audio');
// Observe decoded audio with a zero-gain sink rather than muting the entire browser process.
const browser = await chromium.launch({ channel: 'chrome', headless: !realDesktop, ignoreDefaultArgs: ['--mute-audio'] });
const senderBrowser = realDesktop ? await chromium.launch({ channel: 'chrome', headless: false }) : browser;
try {
    const receiver = await browser.newPage({ locale: 'zh-CN' });
    await receiver.goto(origin);
    await receiver.evaluate(() => {
        document.title = 'XCast receiver fixture';
        const fixture = window as unknown as { receiverCode?: string; receiverFrames: number; receiverEnded: boolean; receiverSocket: WebSocket };
        fixture.receiverFrames = 0; fixture.receiverEnded = false;
        const socket = new WebSocket(location.origin.replace(/^http/, 'ws') + '/api/webcast/v1/signal'); fixture.receiverSocket = socket;
        let registration = ''; let key: { sessionId: string; generation: number; token: string };
        const peer = new RTCPeerConnection({ iceServers: [] });
        (window as unknown as { receiverPeer: RTCPeerConnection }).receiverPeer = peer;
        let answerSent = false;
        const local: RTCIceCandidate[] = []; const remote: RTCIceCandidateInit[] = [];
        const send = (body: object) => socket.send(JSON.stringify({ version: 1, requestId: crypto.randomUUID(), ...body }));
        const ice = (c: RTCIceCandidate) => send({ type: 'ice', ...key, candidate: c.candidate, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex });
        peer.onicecandidate = e => { if (e.candidate) { if (answerSent) ice(e.candidate); else local.push(e.candidate); } };
        peer.ondatachannel = e => {
            const channel = e.channel;
            channel.onmessage = event => {
                const msg = JSON.parse(event.data as string);
                if (msg.type === 'ping') channel.send(JSON.stringify({ ...msg, type: 'pong' }));
                if (msg.type === 'end') { fixture.receiverEnded = true; peer.close(); }
            };
        };
        const video = document.createElement('video'); video.autoplay = true; video.muted = true; document.body.append(video);
        const audioElement = document.createElement('audio'); audioElement.autoplay = true; audioElement.volume = 0.0001; document.body.append(audioElement);
        const media = new MediaStream(); video.srcObject = media;
        let audio: AudioContext;
        const enable = document.createElement('button'); enable.id = 'fixture-audio'; enable.textContent = 'Enable test audio sink'; document.body.append(enable);
        enable.onclick = () => { audio = new AudioContext(); (window as unknown as { receiverAudio: AudioContext }).receiverAudio = audio; void audio.resume(); };
        peer.ontrack = e => {
            if (e.track.kind === 'video') media.addTrack(e.track);
            else {
                audioElement.srcObject = new MediaStream([e.track]); void audioElement.play();
                // Pull decoded audio through an active sink without feeding it back into desktop capture.
                const source = audio.createMediaStreamSource(new MediaStream([e.track]));
                const analyser = audio.createAnalyser(); (window as unknown as { receiverAnalyser: AnalyserNode }).receiverAnalyser = analyser;
                const silent = audio.createGain(); silent.gain.value = 0; source.connect(analyser).connect(silent).connect(audio.destination);
            }
        };
        const frame = () => {
            fixture.receiverFrames++;
            if (fixture.receiverFrames === 1) send({ type: 'status', ...key, state: 'playing' });
            video.requestVideoFrameCallback(frame);
        };
        video.requestVideoFrameCallback(frame);
        socket.onopen = () => send({ type: 'register', name: 'Chrome media fixture', busy: false });
        let incoming = Promise.resolve();
        socket.onmessage = event => { incoming = incoming.then(async () => {
            const msg = JSON.parse(event.data as string);
            if (msg.type === 'registered') { fixture.receiverCode = msg.code; registration = msg.token; }
            if (msg.type === 'pair-request') send({ type: 'accept', sessionId: msg.sessionId, generation: msg.generation, token: registration });
            if (msg.type === 'paired') key = { sessionId: msg.sessionId, generation: msg.generation, token: msg.token };
            if (msg.type === 'offer') {
                await peer.setRemoteDescription({ type: 'offer', sdp: msg.sdp });
                for (const c of remote.splice(0)) await peer.addIceCandidate(c);
                const answer = await peer.createAnswer(); await peer.setLocalDescription(answer);
                send({ type: 'answer', ...key, sdp: answer.sdp }); answerSent = true; local.splice(0).forEach(ice);
            }
            if (msg.type === 'ice' && msg.candidate) {
                const c = { candidate: msg.candidate, sdpMid: msg.sdpMid, sdpMLineIndex: msg.sdpMLineIndex };
                if (peer.remoteDescription) await peer.addIceCandidate(c); else remote.push(c);
            }
        }); };
    });
    await receiver.locator('#fixture-audio').click();
    await receiver.waitForFunction(() => !!(window as unknown as { receiverCode: string }).receiverCode);
    const code = await receiver.evaluate(() => (window as unknown as { receiverCode: string }).receiverCode);
    const sender = await senderBrowser.newPage({ locale: 'zh-CN' });
    const errors: string[] = []; sender.on('pageerror', e => errors.push(e.message));
    await sender.goto(origin);
    await sender.evaluate(({ actualDesktop, noAudio }) => {
        const fixture = window as unknown as { stream: MediaStream; audioContext: AudioContext; captureAnalyser: AnalyserNode };
        if (actualDesktop) {
            const nativeCapture = navigator.mediaDevices.getDisplayMedia.bind(navigator.mediaDevices);
            navigator.mediaDevices.getDisplayMedia = async options => {
                const stream = await nativeCapture(options); fixture.stream = stream;
                const analyser = fixture.audioContext.createAnalyser(); fixture.captureAnalyser = analyser;
                const silent = fixture.audioContext.createGain(); silent.gain.value = 0;
                fixture.audioContext.createMediaStreamSource(stream).connect(analyser).connect(silent).connect(fixture.audioContext.destination);
                return stream;
            };
            document.querySelector('#pair')!.addEventListener('click', () => {
                // Produce ordinary speaker output. Only the real OS loopback capture can pick it up.
                const audio = new AudioContext(); fixture.audioContext = audio; void audio.resume();
                const oscillator = audio.createOscillator(); const gain = audio.createGain();
                gain.gain.value = 0.04; oscillator.frequency.value = 523.25;
                oscillator.connect(gain).connect(audio.destination); oscillator.start();
                setTimeout(() => void audio.close(), 120_000);
            }, { once: true });
            const label = document.createElement('p'); document.body.append(label);
            setInterval(() => { label.textContent = `Actual desktop capture ${new Date().toISOString()}`; }, 33);
            return;
        }
        navigator.mediaDevices.getDisplayMedia = async () => {
            const canvas = document.createElement('canvas'); canvas.width = 640; canvas.height = 360;
            const ctx = canvas.getContext('2d')!; let n = 0;
            const timer = setInterval(() => { ctx.fillStyle = n++ % 2 ? 'blue' : 'green'; ctx.fillRect(0, 0, 640, 360); }, 33);
            const stream = canvas.captureStream(30);
            let audio: AudioContext | undefined;
            if (!noAudio) {
                audio = new AudioContext(); await audio.resume();
                const oscillator = audio.createOscillator(); const target = audio.createMediaStreamDestination(); oscillator.connect(target); oscillator.start();
                target.stream.getAudioTracks().forEach(t => stream.addTrack(t));
            }
            fixture.stream = stream;
            const track = stream.getVideoTracks()[0]!; const stop = track.stop.bind(track);
            track.stop = () => { clearInterval(timer); void audio?.close(); stop(); };
            return stream;
        };
    }, { actualDesktop: realDesktop, noAudio });
    await sender.locator('#code').fill(code); await sender.locator('#pair').click();
    await sender.waitForFunction(() => !(document.querySelector('#share') as HTMLButtonElement).disabled);
    await sender.locator('#share').click();
    if (realDesktop) console.log('Select the entire screen and system audio in the native Chrome picker. No automatic capture permission flags are used.');
    await sender.waitForFunction(() => document.querySelector('main')?.getAttribute('data-stage') === 'casting', undefined, { timeout: realDesktop ? 180_000 : 30_000 });
    if (!realDesktop) {
        assert.equal(await sender.evaluate(() => (window as unknown as { stream: MediaStream }).stream.getAudioTracks().length), noAudio ? 0 : 1);
        if (!noAudio) await receiver.waitForFunction(() => {
            const analyser = (window as unknown as { receiverAnalyser?: AnalyserNode }).receiverAnalyser;
            if (!analyser) return false;
            const values = new Float32Array(analyser.fftSize); analyser.getFloatTimeDomainData(values);
            return values.some(value => Math.abs(value) > 0.0001);
        });
    }
    if (realDesktop) {
        let stats: Record<string, any>[] = [];
        let decodedAudio = { state: 'unavailable', rms: 0 };
        for (let attempt = 0; attempt < 100; attempt++) {
            stats = await receiver.evaluate(async () => [...(await (window as unknown as { receiverPeer: RTCPeerConnection }).receiverPeer.getStats()).values()].filter(s => ['inbound-rtp', 'codec'].includes(s.type)));
            decodedAudio = await receiver.evaluate(() => {
                const fixture = window as unknown as { receiverAudio: AudioContext; receiverAnalyser?: AnalyserNode };
                const values = new Float32Array(fixture.receiverAnalyser?.fftSize ?? 2048); fixture.receiverAnalyser?.getFloatTimeDomainData(values);
                return { state: fixture.receiverAudio.state, rms: Math.sqrt(values.reduce((sum, v) => sum + v * v, 0) / values.length) };
            });
            if (decodedAudio.rms > 0.0001) break;
            await new Promise(resolve => setTimeout(resolve, 100));
        }
        const capture = await sender.evaluate(() => (window as unknown as { stream: MediaStream }).stream.getTracks().map(t => ({ kind: t.kind, settings: t.getSettings() })));
        const audioSource = await sender.evaluate(() => {
            const fixture = window as unknown as { audioContext: AudioContext; captureAnalyser: AnalyserNode };
            const values = new Float32Array(fixture.captureAnalyser.fftSize); fixture.captureAnalyser.getFloatTimeDomainData(values);
            return { state: fixture.audioContext.state, rms: Math.sqrt(values.reduce((sum, v) => sum + v * v, 0) / values.length) };
        });
        mkdirSync('test-results', { recursive: true });
        writeFileSync('test-results/desktop-capture.json', JSON.stringify({ capture, audioSource, decodedAudio, stats }, null, 2));
        assert.ok(decodedAudio.rms > 0.0001, `Real system audio must decode nonzero PCM; source=${JSON.stringify(audioSource)}, receiver=${JSON.stringify(decodedAudio)}`);
        await receiver.locator('video').screenshot({ path: 'test-results/desktop-receiver.png' });
    }
    const before = await receiver.evaluate(() => (window as unknown as { receiverFrames: number }).receiverFrames);
    await receiver.evaluate(() => (window as unknown as { receiverSocket: WebSocket }).receiverSocket.close());
    await receiver.waitForFunction(previous => (window as unknown as { receiverFrames: number }).receiverFrames > previous + 30, before);
    assert.equal(await sender.locator('main').getAttribute('data-stage'), 'casting');
    await sender.locator('#stop').click();
    await receiver.waitForFunction(() => (window as unknown as { receiverEnded: boolean }).receiverEnded);
    assert.ok(await sender.evaluate(() => (window as unknown as { stream: MediaStream }).stream.getTracks().every(t => t.readyState === 'ended')));
    assert.deepEqual(errors, []);
    console.log(`PASS: real Chrome H264${noAudio ? ' video-only' : '/Opus audio/video'} LAN negotiation, actual video output, cloud outage continuation, data-channel stop, and track release (${realDesktop ? 'actual desktop/system audio' : 'synthetic source'}).`);
} finally { if (senderBrowser !== browser) await senderBrowser.close(); await browser.close(); }
