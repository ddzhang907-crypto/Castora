import Ajv from 'ajv';
import standalone from 'ajv/dist/standalone/index.js';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { messageSchema } from '../src/shared/schema.js';

const ajv = new Ajv.default({ code: { source: true, esm: true, lines: true }, allErrors: false, unicode: false });
ajv.addSchema(messageSchema, 'message');
const validator = '// @ts-nocheck\n// Generated from schema.ts; npm run schema. No runtime eval (strict browser CSP).\n' +
    standalone.default(ajv, { validate: 'message' });
mkdirSync('contracts', { recursive: true });
for (const [file, content] of [
    ['src/shared/validator.ts', validator],
    ['contracts/message.schema.json', JSON.stringify(messageSchema, null, 2) + '\n'],
]) {
    if (process.argv.includes('--check')) {
        // Check generated content, independently of checkout/upload line endings.
        if (readFileSync(file!, 'utf8').replace(/\r\n/g, '\n') !== content)
            throw new Error(`Schema drift: ${file}; run npm run schema`);
    } else writeFileSync(file!, content!);
}
