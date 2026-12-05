import { chromium, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import assert from 'node:assert/strict';

const serial = process.env.WEBCAST_TEST_SERIAL;
const runId = process.env.WEBCAST_TEST_RUN;
const origin = process.env.WEBCAST_TEST_ORIGIN ?? 'http://127.0.0.1:18880';
const output = resolve(process.env.WEBCAST_TEST_OUTPUT ?? 'test-results/multi');
const sources = Number(process.env.WEBCAST_TEST_SOURCES ?? 9);
assert.ok(Number.isInteger(sources) && sources >= 2 && sources <= 9);
if (!serial || !runId) throw new Error('Set the explicit device serial and test run identity');
mkdirSync(output, { recursive: true });
const browser = await chromium.launch({ channel: 'chrome', headless: true });
const pages: Page[] = [];
const observed = new Set<string>();
const pause = (ms: number) => new Promise(r => setTimeout(r, ms));
let cycle = -1;
let complete = false;
try {
    const deadline = Date.now() + 540_000;
    while (Date.now() < deadline) {
        let state: { runId: string; phase: string; cycle: number; code: string | null };
        try {
            state = JSON.parse(execFileSync('adb', ['-s', serial, 'shell', 'run-as', 'com.echo.xcast', 'cat', 'cache/webcast-multi.json'],
                { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }));
        } catch { await pause(300); continue; }
        if (state.runId !== runId) { await pause(300); continue; }
        if (state.phase === 'failed') throw new Error('Receiver instrumentation failed');
        if (['full', 'overflow', 'rejoined'].includes(state.phase) && !observed.has(state.phase)) {
            observed.add(state.phase);
            writeFileSync(resolve(output, `${state.phase}.png`), execFileSync('adb', ['-s', serial, 'exec-out', 'screencap', '-p']));
            console.log(`PASS: ${state.phase} simultaneous visible browser streams`);
        }
        if (state.phase === 'complete') {
            assert.equal(pages.length, sources + 1);
            for (const page of pages) await page.waitForFunction(() =>
                (window as unknown as { captured: MediaStream }).captured.getTracks().every(t => t.readyState === 'ended'));
            assert.ok(observed.has('full') && observed.has('rejoined'));
            if (sources === 9) assert.ok(observed.has('overflow'));
            complete = true;
            writeFileSync(resolve(output, 'result.json'), JSON.stringify({ passed: true, syntheticSource: true,
                sources, checks: [`${sources} browsers simultaneously presented`, 'distinct non-overlapping native surfaces',
                    'receiver disconnect ends only first capture', 'survivor stays connected during replacement',
                    'all captures release after receiver stop'] }, null, 2));
            console.log('PASS: multi-browser capture and retirement on real Android receiver');
            break;
        }
        if (state.phase !== 'ready' || state.cycle === cycle || !state.code) { await pause(200); continue; }
        cycle = state.cycle;
        if (cycle === sources) {
            await pages[0]!.waitForFunction(() =>
                (window as unknown as { captured: MediaStream }).captured.getTracks().every(t => t.readyState === 'ended'));
            for (const survivor of pages.slice(1)) assert.ok(await survivor.evaluate(() => {
                const w = window as unknown as { captured: MediaStream; peer: RTCPeerConnection };
                return w.peer.connectionState === 'connected' && w.captured.getTracks().every(t => t.readyState === 'live');
            }));
        }
        const page = await browser.newPage(); pages.push(page);
        page.on('pageerror', error => console.log('Browser error:', error.message));
        page.on('websocket', socket => socket.on('framereceived', frame => {
            try {
                const message = JSON.parse(String(frame.payload)) as { type?: string; code?: string; reason?: string };
                if (['error', 'end', 'signal-offline'].includes(message.type ?? ''))
                    console.log('Signal:', message.type, message.code ?? message.reason ?? '');
            } catch { /* Ignore non-JSON transport diagnostics. */ }
        }));
        await page.addInitScript((index: number) => {
            const w = window as unknown as { captured: MediaStream; peer: RTCPeerConnection };
            const Peer = RTCPeerConnection;
            window.RTCPeerConnection = class extends Peer {
                constructor(configuration?: RTCConfiguration) { super(configuration); w.peer = this; }
            };
            navigator.mediaDevices.getDisplayMedia = async () => {
                const canvas = document.createElement('canvas'); canvas.width = 1280; canvas.height = 720;
                const ctx = canvas.getContext('2d')!;
                let frame = 0;
                const paint = () => {
                    ctx.fillStyle = index % 2 ? '#08795a' : '#1657b9'; ctx.fillRect(0, 0, 1280, 720);
                    ctx.fillStyle = 'white'; ctx.font = '64px sans-serif';
                    ctx.fillText(`Browser ${index + 1}`, 80, 150); ctx.fillText(String(frame++), 80, 280);
                };
                paint(); const timer = setInterval(paint, 33);
                const stream = canvas.captureStream(30);
                const audio = new AudioContext({ sampleRate: 48000 }); await audio.resume();
                const tone = audio.createOscillator(); tone.frequency.value = 440 + index * 110;
                const gain = audio.createGain(); gain.gain.value = 0.02;
                const destination = audio.createMediaStreamDestination(); tone.connect(gain).connect(destination); tone.start();
                destination.stream.getAudioTracks().forEach(track => stream.addTrack(track));
                const video = stream.getVideoTracks()[0]!; const stop = video.stop.bind(video);
                video.stop = () => { clearInterval(timer); tone.stop(); void audio.close(); stop(); };
                w.captured = stream;
                return stream;
            };
        }, cycle);
        await page.goto(origin);
        await page.locator('#code').fill(state.code); await page.locator('#pair').click();
        await page.waitForFunction(() => !(document.querySelector('#share') as HTMLButtonElement).disabled);
        await page.locator('#share').click();
        await page.waitForFunction(() => document.querySelector('main')?.getAttribute('data-stage') === 'casting', undefined, { timeout: 45_000 });
        console.log(`PASS: browser ${cycle + 1} presented`);
    }
    assert.ok(complete, 'Test timed out');
} catch (failure) {
    for (const [index, page] of pages.entries()) console.log('Sender', index + 1, await page.evaluate(() => ({
        status: document.querySelector('#status')?.textContent,
        connection: (window as unknown as { peer?: RTCPeerConnection }).peer?.connectionState,
    })).catch(() => ({})));
    throw failure;
} finally { await browser.close(); }
