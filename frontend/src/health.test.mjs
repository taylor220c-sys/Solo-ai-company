import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readHealth } from './health.ts';

test('只从同源健康接口读取当前状态，并传递取消信号', async (t) => {
  const { signal } = new AbortController();
  const request = t.mock.method(globalThis, 'fetch', async () =>
    Response.json({ groups: ['liveness', 'readiness'], status: 'UP' }),
  );
  assert.equal(await readHealth(signal), 'ready');
  assert.deepEqual(request.mock.calls[0].arguments, [
    '/actuator/health',
    { signal, cache: 'no-store' },
  ]);
});

test('能区分服务不可用、未授权和不符合契约的响应', async (t) => {
  for (const [code, status, expected] of [
    [503, 'DOWN', 'unavailable'],
    [503, 'OUT_OF_SERVICE', 'unavailable'],
    [503, 'UP', 'unknown'],
    [401, 'UP', 'unknown'],
    [200, 'UNKNOWN', 'unknown'],
    [200, undefined, 'unknown'],
  ]) {
    const request = t.mock.method(globalThis, 'fetch', async () =>
      Response.json({ status }, { status: code }),
    );
    assert.equal(await readHealth(new AbortController().signal), expected);
    request.mock.restore();
  }
});

test('取消读取时不返回成功状态', async (t) => {
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    options.signal.throwIfAborted();
  });
  await assert.rejects(readHealth(AbortSignal.abort()), { name: 'AbortError' });
});
