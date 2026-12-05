import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { spawnSync } from 'node:child_process';

const generator = fileURLToPath(new URL('../tools/generate-schema.ts', import.meta.url));
const loader = pathToFileURL(createRequire(import.meta.url).resolve('tsx')).href;
const generatedFiles = ['src/shared/validator.ts', 'contracts/message.schema.json'];

function fixture(run: (root: string, generate: (check?: boolean) => ReturnType<typeof invoke>) => void) {
    const root = mkdtempSync(join(tmpdir(), 'xcast-schema-'));
    mkdirSync(join(root, 'src/shared'), { recursive: true });
    const generate = (check = false) => invoke(root, check);
    try {
        const result = generate();
        assert.equal(result.status, 0, result.stderr);
        run(root, generate);
    } finally {
        assert.equal(dirname(resolve(root)), resolve(tmpdir()));
        assert.ok(basename(root).startsWith('xcast-schema-'));
        rmSync(root, { recursive: true, force: true });
    }
}

function invoke(root: string, check: boolean) {
    return spawnSync(process.execPath, ['--import', loader, generator, ...(check ? ['--check'] : [])],
        { cwd: root, encoding: 'utf8', timeout: 15_000 });
}

test('schema generation check accepts LF and CRLF deployment files', () => fixture((root, generate) => {
    assert.equal(generate(true).status, 0);
    for (const file of generatedFiles) {
        const target = join(root, file);
        const content = readFileSync(target, 'utf8');
        assert.ok(!content.includes('\r'));
        writeFileSync(target, content.replace(/\n/g, '\r\n'));
    }
    const result = generate(true);
    assert.equal(result.status, 0, result.stderr);
}));

test('schema generation check still rejects real validator and schema drift', () => fixture((root, generate) => {
    for (const file of generatedFiles) {
        const target = join(root, file);
        const content = readFileSync(target, 'utf8');
        const changed = content.replace(/"maxLength":\s*64/, '"maxLength":65');
        assert.notEqual(changed, content);
        writeFileSync(target, changed);
        const result = generate(true);
        assert.equal(result.status, 1);
        assert.ok(result.stderr.includes(`Schema drift: ${file}`), result.stderr);
        writeFileSync(target, content);
    }
}));
