import { chromium, expect } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';

const serial = process.env.WEBCAST_TEST_SERIAL;
if (!serial || serial.startsWith('emulator-')) throw new Error('Select a physical receiver with WEBCAST_TEST_SERIAL');
const origin = process.env.WEBCAST_TEST_ORIGIN ?? 'http://127.0.0.1:8080';
const out = resolve(process.env.WEBCAST_EVIDENCE ?? '../../build/harness/webcast-phone');
const adb = (...args: string[]) => execFileSync(process.env.ADB ?? 'adb', ['-s', serial, ...args]);
mkdirSync(out, { recursive: true });
adb('shell', 'uiautomator', 'dump', '/data/local/tmp/castora-web.xml');
const screen = adb('exec-out', 'cat', '/data/local/tmp/castora-web.xml').toString();
const code = process.env.WEBCAST_TEST_CODE ?? screen.match(/(?:Web|网页投屏) · (\d{4} \d{4})/)?.[1];
if (!code) throw new Error('Open the receiving home page with the signaling service connected');
const browser = await chromium.launch({ channel: 'chrome', headless: true });
try {
    const page = await browser.newPage();
    await page.goto(origin);
    // Only the capture source is synthetic. Pairing, ICE, DTLS, codecs, Android output and feedback are real.
    await page.evaluate(() => {
        navigator.mediaDevices.getDisplayMedia = async () => {
            const canvas = document.createElement('canvas');
            canvas.width = 1280; canvas.height = 720;
            const ctx = canvas.getContext('2d')!;
            let frame = 0;
            const draw = () => {
                ctx.fillStyle = '#dfe8ef'; ctx.fillRect(0, 0, 1280, 720);
                ctx.fillStyle = '#283f70'; ctx.font = 'bold 80px sans-serif'; ctx.fillText('Castora', 80, 195);
                ctx.font = '36px sans-serif'; ctx.fillText('Browser sharing', 84, 270);
                ctx.fillStyle = '#7189a1'; ctx.fillRect(84, 424, 1112, 3);
                ctx.beginPath(); ctx.arc(106 + (frame++ * 6) % 1072, 424, 20, 0, Math.PI * 2); ctx.fill();
            };
            draw();
            const timer = setInterval(draw, 33);
            const media = canvas.captureStream(30);
            const audio = new AudioContext();
            const tone = audio.createOscillator(), gain = audio.createGain(), destination = audio.createMediaStreamDestination();
            gain.gain.value = .025; tone.frequency.value = 330; tone.connect(gain).connect(destination); tone.start(); await audio.resume();
            const sound = destination.stream.getAudioTracks()[0];
            if (!sound) throw new Error('Fixture audio track missing');
            media.addTrack(sound);
            window.addEventListener('pagehide', () => { clearInterval(timer); tone.stop(); void audio.close(); }, { once: true });
            return media;
        };
    });
    await page.locator('#code').fill(code.replaceAll(' ', ''));
    await page.locator('#pair').click();
    await expect(page.locator('main')).toHaveAttribute('data-stage', 'ready', { timeout: 15000 });
    await page.locator('#share').click();
    try {
        await expect(page.locator('main')).toHaveAttribute('data-stage', 'casting', { timeout: 25000 });
    } catch (error) {
        console.error('Last browser state', await page.locator('main').getAttribute('data-stage'), await page.locator('#status').innerText());
        throw error;
    }
    console.log('Receiver confirmed actual browser video output');
    writeFileSync(resolve(out, 'browser-presented.txt'), new Date().toISOString());
    await page.screenshot({ path: resolve(out, 'browser-sender.png') });
    const hold = Math.min(120, Math.max(1, Number(process.env.WEBCAST_TEST_HOLD ?? 3)));
    if (process.env.WEBCAST_EXPECT_RECEIVER_STOP === '1') {
        await expect(page.locator('main')).toHaveAttribute('data-stage', 'idle', { timeout: hold * 1000 });
        await expect(page.locator('#status')).toContainText(/receiver ended|电视已结束/i);
    } else {
        await new Promise(resolve => setTimeout(resolve, hold * 1000));
        await page.locator('#stop').click();
    }
    await expect(page.locator('main')).toHaveAttribute('data-stage', 'idle');
    console.log('PASS browser → physical Android receiver, first output and session termination');
} finally { await browser.close(); }
