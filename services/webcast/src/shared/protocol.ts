import { validate } from './validator.js';

export const VERSION = 1;
export const MAX_MESSAGE_BYTES = 65_536;
export const SIGNAL_PATH = '/api/webcast/v1/signal';
export type Failure = 'INVALID_MESSAGE' | 'UNSUPPORTED_VERSION' | 'EXPIRED_CODE' | 'BUSY' |
    'UNAUTHORIZED' | 'STALE_SESSION' | 'INVALID_STATE' | 'RATE_LIMITED' |
    'SIGNAL_OVERFLOW' | 'UNSUPPORTED_MEDIA' | 'TIMEOUT';
type Base = { version: 1; requestId: string };
export type SessionKey = { sessionId: string; generation: number; token: string };
export type Message = Base & (
    { type: 'register'; name: string; busy: boolean } |
    { type: 'registered'; receiverId: string; token: string; code: string | null; expiresAt: number | null } |
    { type: 'availability'; token: string; busy: boolean } |
    { type: 'pair'; code: string } |
    { type: 'pair-request'; sessionId: string; generation: number } |
    ({ type: 'accept' } & SessionKey) |
    ({ type: 'reject'; reason: Failure } & SessionKey) |
    ({ type: 'paired' } & SessionKey) |
    ({ type: 'offer' | 'answer'; sdp: string } & SessionKey) |
    ({ type: 'ice'; candidate: string | null; sdpMid: string | null; sdpMLineIndex: number | null } & SessionKey) |
    ({ type: 'status'; state: 'connecting' | 'playing' } & SessionKey) |
    ({ type: 'end'; reason: string } & SessionKey) |
    { type: 'signal-offline'; sessionId: string; generation: number } |
    { type: 'error'; code: Failure }
);

export function parseMessage(raw: string): Message | undefined {
    if (new TextEncoder().encode(raw).length > MAX_MESSAGE_BYTES) return;
    try { const value: unknown = JSON.parse(raw); return validate(value) ? value as Message : undefined; }
    catch { return; }
}
type Body<T> = T extends unknown ? Omit<T, 'version' | 'requestId'> : never;
export function message(body: Body<Message>, requestId: string = crypto.randomUUID()): Message {
    return { ...body, version: VERSION, requestId } as Message;
}
