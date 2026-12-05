const text = (maxLength: number) => ({ type: 'string', minLength: 1, maxLength });
const nullable = (type: 'string' | 'integer', extra = {}) => ({ type: [type, 'null'], ...extra });
const key = { sessionId: text(128), generation: { type: 'integer', minimum: 1, maximum: 2_147_483_647 }, token: text(128) };
const failures = ['INVALID_MESSAGE', 'UNSUPPORTED_VERSION', 'EXPIRED_CODE', 'BUSY', 'UNAUTHORIZED',
    'STALE_SESSION', 'INVALID_STATE', 'RATE_LIMITED', 'SIGNAL_OVERFLOW', 'UNSUPPORTED_MEDIA', 'TIMEOUT'];
const cases: Record<string, Record<string, unknown>> = {
    register: { name: text(64), busy: { type: 'boolean' } },
    registered: { receiverId: text(128), token: text(128), code: nullable('string', { pattern: '^\\d{8}$' }), expiresAt: nullable('integer', { minimum: 0 }) },
    availability: { token: text(128), busy: { type: 'boolean' } },
    pair: { code: { type: 'string', pattern: '^\\d{8}$' } },
    'pair-request': { sessionId: key.sessionId, generation: key.generation },
    accept: key, reject: { ...key, reason: { enum: failures } }, paired: key,
    offer: { ...key, sdp: text(49_152) }, answer: { ...key, sdp: text(49_152) },
    ice: { ...key, candidate: nullable('string', { maxLength: 2048 }), sdpMid: nullable('string', { maxLength: 64 }),
        sdpMLineIndex: nullable('integer', { minimum: 0, maximum: 8 }) },
    status: { ...key, state: { enum: ['connecting', 'playing'] } },
    end: { ...key, reason: text(128) },
    'signal-offline': { sessionId: key.sessionId, generation: key.generation },
    error: { code: { enum: failures } },
};
export const messageSchema = {
    $schema: 'http://json-schema.org/draft-07/schema#',
    oneOf: Object.entries(cases).map(([type, fields]) => ({
        type: 'object', additionalProperties: false,
        required: ['version', 'type', 'requestId', ...Object.keys(fields)],
        properties: { version: { const: 1 }, type: { const: type }, requestId: text(64), ...fields },
    })),
};
