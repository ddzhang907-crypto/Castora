import { randomBytes, randomInt } from 'node:crypto';
import { message, parseMessage, type Failure, type Message } from '../shared/protocol.js';

export interface Transport { send(value: Message): void; close(): void }
type Client = { io: Transport; opened: number; lastWindow: number; count: number; role?: 'receiver' | 'sender'; receiver?: Receiver; sessions: Set<string> };
type Receiver = { id: string; client: string; token: string; code: string | null; expiresAt: number | null; busy: boolean };
type Session = { id: string; generation: number; receiver: string; sender: string; receiverToken: string; senderToken: string;
    state: 'pending' | 'paired' | 'offered' | 'active'; deadline: number; candidates: Record<'sender' | 'receiver', number> };
const secret = () => randomBytes(32).toString('base64url');
const MAX_RECEIVER_SESSIONS = 9;

/** All mutations run synchronously on Node's event loop. Never awaits between checking and consuming a code. */
export class SignalingHub {
    private readonly clients = new Map<string, Client>();
    private readonly sessions = new Map<string, Session>();
    private readonly codes = new Map<string, Receiver>();
    constructor(private readonly now = Date.now, private readonly createCode = () => randomInt(100_000_000).toString().padStart(8, '0')) {}

    connect(id: string, io: Transport): boolean {
        if (this.clients.size >= 1024 || this.clients.has(id)) { io.close(); return false; }
        this.clients.set(id, { io, opened: this.now(), lastWindow: this.now(), count: 0, sessions: new Set() });
        return true;
    }

    receive(id: string, raw: string): void {
        const client = this.clients.get(id);
        if (!client) return;
        if (this.now() - client.lastWindow >= 5000) { client.count = 0; client.lastWindow = this.now(); }
        const messageLimit = client.role === 'receiver' ? 160 * MAX_RECEIVER_SESSIONS : 160;
        if (++client.count > messageLimit) { this.fail(client, 'RATE_LIMITED'); client.io.close(); this.disconnect(id); return; }
        const msg = parseMessage(raw);
        if (!msg) { this.fail(client, 'INVALID_MESSAGE'); return; }
        if (msg.type === 'register') {
            if (client.role) return this.fail(client, 'INVALID_STATE', msg.requestId);
            client.role = 'receiver';
            client.receiver = { id: secret(), client: id, token: secret(), code: null, expiresAt: null, busy: msg.busy };
            this.issueCode(client.receiver, msg.requestId);
            return;
        }
        if (msg.type === 'pair') {
            if (client.role) return this.fail(client, 'INVALID_STATE', msg.requestId);
            const receiver = this.codes.get(msg.code);
            if (!receiver || (receiver.expiresAt ?? 0) <= this.now()) return this.fail(client, 'EXPIRED_CODE', msg.requestId);
            const target = this.clients.get(receiver.client);
            if (!target || receiver.busy || target.sessions.size >= MAX_RECEIVER_SESSIONS) return this.fail(client, 'BUSY', msg.requestId);
            this.revokeCode(receiver);
            receiver.busy = true;
            const session: Session = { id: secret(), generation: 1, receiver: receiver.client, sender: id,
                receiverToken: secret(), senderToken: secret(), state: 'pending', deadline: this.now() + 10_000,
                candidates: { sender: 0, receiver: 0 } };
            this.sessions.set(session.id, session);
            client.role = 'sender'; client.sessions.add(session.id); target.sessions.add(session.id);
            target.io.send(message({ type: 'pair-request', sessionId: session.id, generation: session.generation }, msg.requestId));
            return;
        }
        if (msg.type === 'availability') {
            const r = client.receiver;
            if (!r || msg.token !== r.token) return this.fail(client, 'UNAUTHORIZED', msg.requestId);
            r.busy = msg.busy; this.issueCode(r, msg.requestId); return;
        }
        if (!('sessionId' in msg) || !('token' in msg)) return this.fail(client, 'INVALID_STATE', msg.requestId);
        const s = this.sessions.get(msg.sessionId);
        if (!s || !client.sessions.has(s.id) || msg.generation !== s.generation) return this.fail(client, 'STALE_SESSION', msg.requestId);
        const receiver = id === s.receiver;
        const expected = s.state === 'pending' && receiver ? client.receiver?.token : receiver ? s.receiverToken : s.senderToken;
        if (msg.token !== expected) return this.fail(client, 'UNAUTHORIZED', msg.requestId);
        if (msg.type === 'accept' || msg.type === 'reject') {
            if (!receiver || s.state !== 'pending') return this.fail(client, 'INVALID_STATE', msg.requestId);
            if (msg.type === 'reject') { this.fail(this.clients.get(s.sender), msg.reason, msg.requestId); this.finish(s); return; }
            s.state = 'paired'; s.deadline = this.now() + 45_000;
            this.clients.get(s.sender)?.io.send(message({ type: 'paired', sessionId: s.id, generation: s.generation, token: s.senderToken }, msg.requestId));
            client.io.send(message({ type: 'paired', sessionId: s.id, generation: s.generation, token: s.receiverToken }, msg.requestId));
            return;
        }
        if (s.state === 'pending') return this.fail(client, 'INVALID_STATE', msg.requestId);
        const peer = this.clients.get(receiver ? s.sender : s.receiver);
        const relay = () => peer?.io.send({ ...msg, token: receiver ? s.senderToken : s.receiverToken } as Message);
        switch (msg.type) {
            case 'offer':
                if (receiver || s.state !== 'paired') return this.fail(client, 'INVALID_STATE', msg.requestId);
                s.state = 'offered'; relay(); break;
            case 'answer':
                if (!receiver || s.state !== 'offered') return this.fail(client, 'INVALID_STATE', msg.requestId);
                s.state = 'active'; s.deadline = this.now() + 8 * 60 * 60_000; relay(); break;
            case 'ice':
                if (s.state !== 'offered' && s.state !== 'active') return this.fail(client, 'INVALID_STATE', msg.requestId);
                if (++s.candidates[receiver ? 'receiver' : 'sender'] > 128) {
                    this.fail(client, 'SIGNAL_OVERFLOW', msg.requestId); this.finish(s); return;
                }
                relay(); break;
            case 'status':
                if (!receiver || s.state !== 'active') return this.fail(client, 'INVALID_STATE', msg.requestId);
                relay(); break;
            case 'end': relay(); this.finish(s); break;
            default: this.fail(client, 'INVALID_STATE', msg.requestId);
        }
    }

    disconnect(id: string): void {
        const c = this.clients.get(id);
        if (!c) return;
        this.clients.delete(id);
        if (c.receiver) this.revokeCode(c.receiver);
        for (const identity of c.sessions) {
            const s = this.sessions.get(identity);
            if (!s) continue;
            const peer = this.clients.get(id === s.receiver ? s.sender : s.receiver);
            if (s.state === 'active') {
                // No cloud close is translated into media end. The receiver reports actual availability.
                if (peer) { peer.sessions.delete(s.id); peer.io.send(message({ type: 'signal-offline', sessionId: s.id, generation: s.generation })); }
                this.sessions.delete(s.id);
            } else {
                this.fail(peer, 'TIMEOUT');
                peer?.io.send(message({ type: 'signal-offline', sessionId: s.id, generation: s.generation }));
                this.finish(s);
            }
        }
    }

    tick(): void {
        for (const [id, c] of this.clients) {
            if (!c.role && this.now() - c.opened > 10_000) { c.io.close(); this.disconnect(id); }
            else if (c.receiver?.code && (c.receiver.expiresAt ?? 0) <= this.now()) this.issueCode(c.receiver);
        }
        for (const s of this.sessions.values()) if (s.deadline <= this.now()) {
            if (s.state === 'active') {
                for (const id of [s.receiver, s.sender]) {
                    const c = this.clients.get(id);
                    if (c) { c.sessions.delete(s.id); c.io.send(message({ type: 'signal-offline', sessionId: s.id, generation: s.generation })); }
                }
                this.sessions.delete(s.id);
            } else {
                this.fail(this.clients.get(s.sender), 'TIMEOUT'); this.fail(this.clients.get(s.receiver), 'TIMEOUT');
                this.clients.get(s.receiver)?.io.send(message({ type: 'signal-offline', sessionId: s.id, generation: s.generation }));
                this.finish(s);
            }
        }
    }

    private finish(s: Session): void {
        this.sessions.delete(s.id);
        for (const id of [s.receiver, s.sender]) {
            const c = this.clients.get(id);
            if (!c || !c.sessions.delete(s.id)) continue;
            if (c.receiver) { c.receiver.busy = false; this.issueCode(c.receiver); }
            else { c.io.close(); this.clients.delete(id); }
        }
    }
    private revokeCode(r: Receiver): void { if (r.code) this.codes.delete(r.code); r.code = null; r.expiresAt = null; }
    private issueCode(r: Receiver, requestId?: string): void {
        this.revokeCode(r);
        if (!r.busy && (this.clients.get(r.client)?.sessions.size ?? MAX_RECEIVER_SESSIONS) < MAX_RECEIVER_SESSIONS) {
            let code = this.createCode();
            for (let attempts = 0; this.codes.has(code); attempts++) {
                if (attempts >= 32) { this.fail(this.clients.get(r.client), 'BUSY'); return; }
                code = this.createCode();
            }
            r.code = code; r.expiresAt = this.now() + 300_000; this.codes.set(code, r);
        }
        this.clients.get(r.client)?.io.send(message({ type: 'registered', receiverId: r.id, token: r.token,
            code: r.code, expiresAt: r.expiresAt }, requestId));
    }
    private fail(c: Client | undefined, code: Failure, requestId?: string): void { c?.io.send(message({ type: 'error', code }, requestId)); }
    get counts() { return { connections: this.clients.size, sessions: this.sessions.size, codes: this.codes.size }; }
}
