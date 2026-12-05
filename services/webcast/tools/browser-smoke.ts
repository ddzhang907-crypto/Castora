import { chromium, expect, type Page } from '@playwright/test';
import assert from 'node:assert/strict';
import WebSocket from 'ws';
import { message, parseMessage, type Message } from '../src/shared/protocol.js';

const origin = process.env.WEBCAST_TEST_ORIGIN ?? 'http://127.0.0.1:8080';
const browser = await chromium.launch({ channel: 'chrome', headless: true });
const errors: string[] = [];
const sockets: WebSocket[] = [];

async function pairReceiver(page: Page) {
    const socket = new WebSocket(origin.replace(/^http/, 'ws') + '/api/webcast/v1/signal');
    sockets.push(socket);
    const received: Message[] = [];
    socket.on('message', data => {
        const msg = parseMessage(data.toString()); if (!msg) return;
        received.push(msg);
        if (msg.type === 'pair-request') {
            const registered = received.find(m => m.type === 'registered');
            if (registered?.type === 'registered') socket.send(JSON.stringify(message({ type: 'accept', sessionId: msg.sessionId, generation: msg.generation, token: registered.token })));
        }
    });
    await new Promise<void>((resolve, reject) => { socket.once('open', resolve); socket.once('error', reject); });
    socket.send(JSON.stringify(message({ type: 'register', name: 'Browser smoke receiver', busy: false })));
    await expect.poll(() => received.some(m => m.type === 'registered')).toBe(true);
    const registered = received.find(m => m.type === 'registered');
    assert.ok(registered?.type === 'registered' && registered.code);
    await page.locator('#code').fill(registered.code.slice(0, 4) + ' ' + registered.code.slice(4));
    await page.locator('#pair').click();
    await expect(page.locator('#share')).toBeEnabled();
    await expect(page.locator('#next-step')).toContainText('选择分享内容');
    return received;
}

try {
    const english = await browser.newPage({ locale: 'en-US' });
    await english.goto(origin);
    await expect(english.locator('h1')).toHaveText('Share your screen');
    await expect(english.locator('#pair')).toHaveText('Connect');
    await english.close();
    const page = await browser.newPage({ locale: 'zh-CN', viewport: { width: 1440, height: 1000 } });
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(origin);
    assert.equal(await page.locator('#quality').inputValue(), '1080');
    assert.equal(await page.locator('#share').isDisabled(), true);
    assert.equal(await page.locator('#stop').isVisible(), false);
    assert.equal(await page.locator('video, #preview, #choose').count(), 0);
    const code = page.locator('#code');
    for (const value of ['0123 4567', '01234567', '123 45678', '0123 45670']) {
        await code.fill(value);
        assert.equal(await code.evaluate(input => (input as HTMLInputElement).checkValidity()),
            value === '0123 4567' || value === '01234567');
    }
    await code.fill('');
    const panelWidth = (await page.locator('.cast-panel').boundingBox())!.width;
    assert.ok(panelWidth >= 680 && panelWidth <= 760, 'Desktop layout should stay comfortably compact');
    await page.screenshot({ path: 'test-results/webcast-home.png' });
    for (const width of [1920, 900, 390, 320]) {
        await page.setViewportSize({ width, height: 1000 });
        assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
        const input = (await page.locator('#code').boundingBox())!;
        const button = (await page.locator('#pair').boundingBox())!;
        assert.ok(input.x + input.width <= button.x, 'Code input and button must not overlap');
        await page.screenshot({ path: `test-results/webcast-${width}.png`, fullPage: true });
    }
    await page.setViewportSize({ width: 1440, height: 1000 });
    const received = await pairReceiver(page);
    assert.equal(await page.locator('#pair-form').isVisible(), true);
    assert.equal(await page.locator('#code').isDisabled(), true);
    await page.screenshot({ path: 'test-results/webcast-ready.png' });
    // Synthetic capture exercises cancellation and single-click start, not OS permissions.
    await page.evaluate(() => {
        const fixture = window as unknown as { testTrack: MediaStreamTrack; choices: number; options: DisplayMediaStreamOptions };
        fixture.choices = 0;
        navigator.mediaDevices.getDisplayMedia = async options => {
            fixture.options = options!;
            if (++fixture.choices === 1) throw new DOMException('Cancelled', 'NotAllowedError');
            const canvas = document.createElement('canvas'); canvas.width = 1280; canvas.height = 720;
            const draw = canvas.getContext('2d')!; draw.fillStyle = '#b84a20'; draw.fillRect(0, 0, 1280, 720);
            const stream = canvas.captureStream(5); fixture.testTrack = stream.getVideoTracks()[0]!;
            return stream;
        };
    });
    await page.locator('#share').click();
    await expect(page.locator('#status')).toContainText('已取消选择');
    assert.equal(await page.locator('main').getAttribute('data-stage'), 'ready');
    assert.equal(await page.locator('#share').isEnabled(), true);
    assert.equal(received.some(msg => msg.type === 'offer'), false, 'Cancellation must keep pairing without sending an offer');
    await page.locator('#share').click();
    await expect.poll(() => received.some(msg => msg.type === 'offer')).toBe(true);
    const offer = received.find(msg => msg.type === 'offer');
    assert.ok(offer?.type === 'offer');
    assert.match(offer.sdp, /m=video/); assert.match(offer.sdp, /m=audio/); assert.match(offer.sdp, /a=inactive/);
    const capture = await page.evaluate(() => {
        const fixture = window as unknown as { choices: number; options: DisplayMediaStreamOptions };
        return { choices: fixture.choices, height: (fixture.options.video as MediaTrackConstraints).height };
    });
    assert.equal(capture.choices, 2, 'Each start click opens the chooser once, including the cancelled attempt');
    assert.deepEqual(capture.height, { max: 1080, ideal: 1080 });
    assert.equal(await page.locator('#share').isDisabled(), true);
    await page.locator('#stop').click();
    assert.equal(await page.evaluate(() => (window as unknown as { testTrack: MediaStreamTrack }).testTrack.readyState), 'ended');
    assert.equal(await page.locator('main').getAttribute('data-stage'), 'idle');

    // Disconnect while the native picker is pending: a late grant must never start a cast.
    await page.reload();
    const lateReceived = await pairReceiver(page);
    await page.evaluate(() => {
        navigator.mediaDevices.getDisplayMedia = () => new Promise(resolve => {
            (window as unknown as { grantCapture: () => void }).grantCapture = () => {
                const canvas = document.createElement('canvas'); canvas.width = 1280; canvas.height = 720;
                const stream = canvas.captureStream(5);
                (window as unknown as { lateTrack: MediaStreamTrack }).lateTrack = stream.getVideoTracks()[0]!;
                resolve(stream);
            };
        });
    });
    await page.locator('#share').click();
    assert.equal(await page.locator('main').getAttribute('data-stage'), 'sharing');
    assert.equal(await page.locator('#share').isDisabled(), true);
    await page.locator('#stop').click();
    await page.evaluate(() => (window as unknown as { grantCapture: () => void }).grantCapture());
    await page.waitForFunction(() => (window as unknown as { lateTrack: MediaStreamTrack }).lateTrack.readyState === 'ended');
    assert.equal(await page.locator('main').getAttribute('data-stage'), 'idle');
    assert.equal(lateReceived.some(msg => msg.type === 'offer'), false);
    assert.deepEqual(errors, []);
    console.log('PASS: compact responsive layout, 1080P default, cancellation retry, single-click capture and start, optional audio, stop and late-capture cleanup.');
} finally { sockets.forEach(socket => socket.terminate()); await browser.close(); }
