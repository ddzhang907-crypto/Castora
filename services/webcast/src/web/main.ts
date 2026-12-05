import './style.css';
import { label, localizePage } from './language.js';
import { message, parseMessage, SIGNAL_PATH, type Message, type SessionKey } from '../shared/protocol.js';
import { requestDesktop, requireVideo, stopCapture } from './capture.js';
import { SenderController } from './sender-controller.js';

localizePage();
const element = <T extends HTMLElement>(id: string) => document.getElementById(id) as T;
const status = element('status');
const pair = element<HTMLButtonElement>('pair');
const share = element<HTMLButtonElement>('share');
const stop = element<HTMLButtonElement>('stop');
const mute = element<HTMLInputElement>('mute');
const quality = element<HTMLSelectElement>('quality');
function showStage(stage: 'idle' | 'pairing' | 'ready' | 'sharing' | 'connecting' | 'casting') {
    document.querySelector('main')!.dataset.stage = stage;
    element('next-step').textContent = ({
        idle: label('输入电视上的投屏码，连接后即可开始。'),
        pairing: label('正在连接投屏码对应的电视。'),
        ready: label('点击开始投屏，在浏览器中选择分享内容。'),
        sharing: label('请在浏览器中选择要分享的窗口、标签页或屏幕。'),
        connecting: label('等待电视显示画面。'),
        casting: label('电视正在显示你分享的内容。'),
    })[stage];
    const active = stage === 'connecting' || stage === 'casting';
    element('connection-state').textContent = ({ idle: label('尚未连接'), pairing: label('正在连接'), ready: label('电视已连接'), sharing: label('正在选择内容'), connecting: label('正在准备画面'), casting: label('正在投屏') })[stage];
    element<HTMLInputElement>('code').disabled = stage !== 'idle';
    pair.textContent = stage === 'idle' ? label('连接') : stage === 'pairing' ? label('连接中…') : label('已连接');
    pair.disabled = stage !== 'idle';
    stop.hidden = stage === 'idle';
    stop.textContent = active ? label('结束投屏') : label('断开连接');
    share.disabled = !key || active || stage === 'sharing';
    share.textContent = stage === 'casting' ? label('正在投屏') : stage === 'connecting' ? label('正在连接…') : stage === 'sharing' ? label('正在选择…') : label('开始投屏');
    quality.disabled = active || stage === 'sharing';
    element('diagnostics').hidden = !active;
    document.querySelector<HTMLElement>('.mute')!.hidden = !active || !stream?.getAudioTracks().some(track => track.readyState === 'live');
    mute.disabled = !active;
}
let socket: WebSocket | undefined;
let key: SessionKey | undefined;
let pc: RTCPeerConnection | undefined;
let stream: MediaStream | undefined;
let control: RTCDataChannel | undefined;
let senderController: SenderController | undefined;
let epoch = 0;
let captureAttempt = 0;
let cloud = true;
let heartbeat: ReturnType<typeof setInterval> | undefined;
let iceTimeout: ReturnType<typeof setTimeout> | undefined;
let connectTimeout: ReturnType<typeof setTimeout> | undefined;
let lastPong = 0;
let pendingIce: RTCIceCandidateInit[] = [];
let localIce: RTCIceCandidate[] = [];
let offerSent = false;
let incoming = Promise.resolve();
const send = (msg: Message) => { if (socket?.readyState === WebSocket.OPEN && cloud) socket.send(JSON.stringify(msg)); };
const say = (text: string, tone: 'neutral' | 'warning' | 'error' = 'neutral') => { status.textContent = label(text); status.dataset.tone = tone; };
function cleanup(reason = label('已断开，可以输入新投屏码。'), notify = true, tone: 'neutral' | 'warning' | 'error' = 'error') {
    epoch++; captureAttempt++;
    senderController?.stop(); senderController = undefined;
    element('stream-quality').textContent = '';
    if (notify && key) {
        if (control?.readyState === 'open') control.send(JSON.stringify({ type: 'end', sessionId: key.sessionId, generation: key.generation }));
        send(message({ type: 'end', ...key, reason: 'user-ended' }));
    }
    clearInterval(heartbeat); clearTimeout(iceTimeout); clearTimeout(connectTimeout);
    heartbeat = undefined; iceTimeout = undefined; connectTimeout = undefined;
    stopCapture(stream); stream = undefined;
    control?.close(); control = undefined;
    pc?.close(); pc = undefined;
    const old = socket; socket = undefined; old?.close();
    key = undefined; pendingIce = []; localIce = []; offerSent = false; cloud = true;
    stop.disabled = true; mute.checked = false;
    quality.disabled = false;
    showStage('idle');
    say(reason, reason ? tone : 'neutral');
}
element<HTMLFormElement>('pair-form').addEventListener('submit', event => {
    event.preventDefault();
    const code = element<HTMLInputElement>('code').value.replace(' ', '');
    if (!/^\d{8}$/.test(code)) return;
    cleanup(''); pair.disabled = true; stop.disabled = false;
    showStage('pairing');
    const generation = epoch;
    const ws = new WebSocket(new URL(SIGNAL_PATH, location.href).href.replace(/^http/, 'ws'));
    socket = ws;
    connectTimeout = setTimeout(() => { if (generation === epoch) cleanup(label('连接超时，请确认电视在线后重试。')); }, 15_000);
    ws.onopen = () => { if (generation === epoch) send(message({ type: 'pair', code })); };
    ws.onmessage = event => {
        if (generation !== epoch) return;
        const msg = typeof event.data === 'string' ? parseMessage(event.data) : undefined;
        if (!msg) { cleanup(label('服务消息无效，请重新连接。')); return; }
        incoming = incoming.then(async () => { if (generation === epoch) await receive(msg); }).catch(() => {
            if (generation === epoch) cleanup(label('协商失败，请重新投屏。'));
        });
    };
    ws.onclose = () => {
        if (generation !== epoch) return;
        cloud = false;
        if (pc?.connectionState === 'connected') say('');
        else cleanup(label('连接已断开，请使用电视上的新投屏码重试。'), false);
    };
    ws.onerror = () => { /* onclose owns cleanup; never end an active peer solely for a cloud error */ };
});

async function receive(msg: Message) {
    if (msg.type === 'paired') {
        key = { sessionId: msg.sessionId, generation: msg.generation, token: msg.token };
        clearTimeout(connectTimeout);
        connectTimeout = setTimeout(() => cleanup(label('等待分享超时，请重新配对。')), 45_000);
        showStage('ready'); say(''); return;
    }
    if (msg.type === 'error') {
        const text: Partial<Record<typeof msg.code, string>> = { EXPIRED_CODE: label('投屏码已失效，请输入电视上的新码。'),
            BUSY: label('连接设备超过限制，请断开一台设备后重试。'), UNSUPPORTED_MEDIA: label('接收设备暂不支持网页投屏媒体。'),
            RATE_LIMITED: label('尝试次数过多，请一分钟后重试。'), TIMEOUT: label('连接超时，请使用电视上的新投屏码重试。'),
            STALE_SESSION: label('这次连接已失效，请重新输入投屏码。') };
        cleanup(text[msg.code] ?? label('连接未能完成，请重新输入电视上的投屏码。'), true,
            ['BUSY', 'RATE_LIMITED', 'EXPIRED_CODE'].includes(msg.code) ? 'warning' : 'error'); return;
    }
    if (!('sessionId' in msg) || msg.sessionId !== key?.sessionId || msg.generation !== key.generation) return;
    if ('token' in msg && msg.token !== key.token) return;
    if (msg.type === 'signal-offline') { cloud = false; return; }
    if (msg.type === 'end') { cleanup(label('电视已结束投屏。'), false, 'neutral'); return; }
    const current = pc;
    if (!current) return;
    if (msg.type === 'answer') {
        await current.setRemoteDescription({ type: 'answer', sdp: msg.sdp });
        for (const candidate of pendingIce.splice(0)) { if (pc !== current) return; await current.addIceCandidate(candidate); }
    } else if (msg.type === 'ice' && msg.candidate) {
        const candidate = { candidate: msg.candidate, sdpMid: msg.sdpMid, sdpMLineIndex: msg.sdpMLineIndex };
        if (current.remoteDescription) await current.addIceCandidate(candidate);
        else if (pendingIce.length < 128) pendingIce.push(candidate);
        else cleanup(label('候选地址过多，请重新连接。'));
    } else if (msg.type === 'status' && msg.state === 'playing') { showStage('casting'); say(''); }
}

share.addEventListener('click', async () => {
    if (!key || pc || share.disabled) return;
    const generation = epoch, attempt = ++captureAttempt;
    showStage('sharing'); say('');
    let acquired: MediaStream;
    try {
        // Keep the browser's native chooser in this click's activation; selection starts the cast.
        acquired = await requestDesktop(quality.value === '1080' ? 1080 : 720);
        if (generation !== epoch || attempt !== captureAttempt) { stopCapture(acquired); return; }
        requireVideo(acquired);
    } catch (error) {
        if (generation !== epoch || attempt !== captureAttempt) return;
        showStage('ready');
        const cancelled = error instanceof DOMException && error.name === 'NotAllowedError';
        say(cancelled ? label('已取消选择，点击开始投屏即可重试。') : label('未能取得画面，请使用支持屏幕共享的浏览器重试。'), cancelled ? 'neutral' : 'error');
        return;
    }
    stream = acquired;
    mute.checked = false;
    showStage('connecting');
    try {
        const current = new RTCPeerConnection({ iceServers: [], bundlePolicy: 'max-bundle' });
        pc = current;
        for (const track of acquired.getTracks()) {
            track.addEventListener('ended', () => { if (generation === epoch) cleanup(label('屏幕或系统声音分享已停止。'), true, 'neutral'); }, { once: true });
            current.addTrack(track, acquired);
        }
        for (const transceiver of current.getTransceivers()) {
            const kind = transceiver.sender.track?.kind;
            const codecs = RTCRtpSender.getCapabilities(kind ?? '')?.codecs.filter(c =>
                kind === 'video' ? ['video/h264', 'video/rtx'].includes(c.mimeType.toLowerCase()) : c.mimeType.toLowerCase() === 'audio/opus');
            if (!codecs?.length) throw new Error(label('浏览器缺少 H.264 或 Opus 编码能力。'));
            transceiver.direction = 'sendonly'; transceiver.setCodecPreferences(codecs);
        }
        // Keep the receiver's established SDP envelope without capturing or synthesizing audio.
        if (!acquired.getAudioTracks().length) current.addTransceiver('audio', { direction: 'inactive' });
        const videoSender = current.getSenders().find(sender => sender.track?.kind === 'video')!;
        senderController = new SenderController(current, videoSender, quality.value === '1080' ? 1080 : 720,
            () => generation === epoch && pc === current, state => {
                const { sample } = state;
                const size = sample.width && sample.height ? `${sample.width} × ${sample.height}` : label('正在取得画面信息');
                const fps = sample.fps === null ? '' : ` · ${Math.round(sample.fps)}fps`;
                const condition = !state.adjustable ? label('，浏览器暂时无法自动调整清晰度。') : state.tier > state.ceiling ?
                    state.reason === 'encoder' ? label('，已降低清晰度以保持流畅。') : label('，网络较弱，已降低清晰度。') : label('，优先保持低延迟。');
                element('stream-quality').textContent = `${label('当前画面')} ${size}${fps}${condition}`;
            });
        control = current.createDataChannel('webcast-control-v1', { ordered: true });
        control.onopen = () => {
            if (generation !== epoch) return;
            lastPong = Date.now();
            heartbeat = setInterval(() => {
                if (Date.now() - lastPong > 20_000) { cleanup(label('电视连接已超时。')); return; }
                if (control?.readyState === 'open' && key) control.send(JSON.stringify({ type: 'ping', sessionId: key.sessionId, generation: key.generation }));
            }, 5000);
        };
        control.onmessage = event => {
            if (generation !== epoch || typeof event.data !== 'string' || event.data.length > 1024) return;
            try {
                const value = JSON.parse(event.data);
                if (!key || value.sessionId !== key.sessionId || value.generation !== key.generation) return;
                if (value.type === 'end') cleanup(label('电视已结束投屏。'), false, 'neutral');
                if (value.type === 'pong') lastPong = Date.now();
                if (value.type === 'ping' && control?.readyState === 'open') control.send(JSON.stringify({ ...value, type: 'pong' }));
            } catch { /* ignore malformed bounded control message */ }
        };
        current.onicecandidate = event => {
            if (generation !== epoch || !event.candidate) return;
            if (!offerSent) { if (localIce.length < 128) localIce.push(event.candidate); else cleanup(label('候选地址过多。')); }
            else sendIce(event.candidate);
        };
        current.onconnectionstatechange = () => {
            if (generation !== epoch) return;
            if (current.connectionState === 'connected') {
                senderController?.start();
                clearTimeout(connectTimeout); clearTimeout(iceTimeout); iceTimeout = undefined;
                say('');
            } else if (current.connectionState === 'failed') cleanup(label('局域网连接失败，请检查两端网络和 Wi-Fi 隔离设置。'));
            else if (current.connectionState === 'disconnected' && !iceTimeout) iceTimeout = setTimeout(() => cleanup(label('局域网连接中断。')), 10_000);
        };
        const offer = await current.createOffer();
        if (generation !== epoch) return;
        await current.setLocalDescription(offer);
        if (generation !== epoch || !key) return;
        send(message({ type: 'offer', ...key, sdp: offer.sdp! })); offerSent = true;
        localIce.splice(0).forEach(sendIce);
        mute.disabled = false; showStage('connecting'); say('');
    } catch (error) {
        if (generation !== epoch) return;
        if (error instanceof DOMException) {
            cleanup(label('投屏连接未能建立，请重新连接后重试。'));
        } else cleanup(error instanceof Error ? error.message : label('投屏连接未能建立，请重新连接后重试。'));
    }
});
function sendIce(candidate: RTCIceCandidate) {
    if (key) send(message({ type: 'ice', ...key, candidate: candidate.candidate, sdpMid: candidate.sdpMid, sdpMLineIndex: candidate.sdpMLineIndex }));
}
mute.addEventListener('change', () => stream?.getAudioTracks().forEach(track => { track.enabled = !mute.checked; }));
stop.addEventListener('click', () => cleanup(undefined, true, 'neutral'));
window.addEventListener('pagehide', () => cleanup(undefined, true, 'neutral'));

showStage('idle');
