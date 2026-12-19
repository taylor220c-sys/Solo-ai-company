import assert from 'node:assert/strict';
import { test } from 'node:test';
import { errorMessage, needsSessionCheck } from './platform.ts';
import {
  changeStatus, createModel, createProvider, listModels, listProviders, replaceCredential, testConnection,
} from './model.ts';

const provider = {
  id: 'p1', name: '连接 A', authType: 'BEARER', baseUrl: 'https://example.test/v1',
  hasCredential: true, enabled: true, version: 2, createdAt: '2026-01-01T00:00:00Z',
};
const model = {
  id: 'm1', providerId: provider.id, remoteModel: 'Demo', kind: 'CHAT',
  enabled: true, version: 5, createdAt: provider.createdAt,
};
const usage = { requestId: 'r1', durationMs: 12, attempts: 1, inputTokens: 8, outputTokens: null, dimension: null };
const signal = new AbortController().signal;

function response(data, status = 200, code = 200) {
  return Response.json({ data, code, message: 'untrusted server message' }, { status });
}

test('按连接查询模型，拒绝其他连接的结果或缺少版本的记录', async (t) => {
  const providers = { list: [provider], page: 1, pageSize: 20, total: 1 };
  const models = { list: [model], page: 2, pageSize: 20, total: 21 };
  const replies = [providers, models, models, { ...providers, list: [{ ...provider, version: null }] }];
  const fetch = t.mock.method(globalThis, 'fetch', async () => response(replies.shift()));
  assert.deepEqual(await listProviders(1, signal), providers);
  assert.deepEqual(await listModels(provider.id, 2, signal), models);
  await assert.rejects(listModels('another', 2, signal), { code: 1099 });
  await assert.rejects(listProviders(1, signal), { code: 1099 });
  const calls = fetch.mock.calls.map(call => call.arguments);
  assert.equal(calls[0][0], '/api/v1/model-providers?page=1&pageSize=20');
  assert.equal(calls[1][0], '/api/v1/models?providerId=p1&page=2&pageSize=20');
  for (const [, options] of calls) assert.equal(options.signal, signal);
});

test('密钥只放在创建或换钥请求体，测试只带模型和连接的版本', async (t) => {
  const data = [provider, provider, provider, model, model, provider, usage];
  const fetch = t.mock.method(globalThis, 'fetch', async () => response(data.shift()));
  await createProvider('token', ' 连接 A ', provider.baseUrl, 'BEARER', 'placeholder');
  await createProvider('token', '内网', 'http://10.0.0.2:8080/v1', 'NONE', 'ignored');
  await replaceCredential('token', provider, 'replacement');
  await createModel('token', provider.id, model.remoteModel, 'CHAT');
  await changeStatus('token', model);
  await changeStatus('token', { ...provider, enabled: false });
  assert.deepEqual(await testConnection('token', provider, model), usage);
  const calls = fetch.mock.calls.map(({ arguments: [url, options] }) => {
    assert.equal(options.headers.get('X-CSRF-TOKEN'), 'token');
    assert.equal(options.headers.get('Content-Type'), 'application/json');
    assert.equal(options.credentials, 'same-origin');
    assert.equal(options.redirect, 'error');
    assert.equal(options.cache, 'no-store');
    return [url, options.method, JSON.parse(options.body)];
  });
  assert.deepEqual(calls, [
    ['/api/v1/model-providers', 'POST', { name: provider.name, baseUrl: provider.baseUrl, authType: 'BEARER', apiKey: 'placeholder' }],
    ['/api/v1/model-providers', 'POST', { name: '内网', baseUrl: 'http://10.0.0.2:8080/v1', authType: 'NONE' }],
    ['/api/v1/model-providers/p1/credential', 'PUT', { version: 2, apiKey: 'replacement' }],
    ['/api/v1/models', 'POST', { providerId: 'p1', remoteModel: 'Demo', kind: 'CHAT' }],
    ['/api/v1/models/m1/status', 'PUT', { version: 5, enabled: false }],
    ['/api/v1/model-providers/p1/status', 'PUT', { version: 2, enabled: true }],
    ['/api/v1/models/m1/test-connection', 'POST', { version: 5, providerVersion: 2 }],
  ]);
});

test('无效地址、密钥、模型标识和停用状态不发送请求', async (t) => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => response(null));
  for (const url of ['http://example.test', 'https://user@example.test', 'ftp://host',
    'https://example.test/v1?key=x', 'https://example.test/#fragment', 'https://example.test/../v1',
    'https://example.test/%2e%2e/v1']) {
    assert.throws(() => createProvider('token', '连接', url, 'BEARER', 'invalid'), { code: 2000 });
  }
  assert.throws(() => replaceCredential('token', provider, ' '), { code: 2000 });
  assert.throws(() => replaceCredential('token', provider, 'invalid\u0000key'), { code: 2000 });
  for (const url of ['http://10.0.0.2/v1', 'http://example.test:80/v1']) {
    assert.throws(() => createProvider('token', '内网', url, 'NONE'), { code: 2000 });
  }
  assert.throws(() => createModel('token', provider.id, 'a'.repeat(257), 'CHAT'), { code: 2000 });
  await assert.rejects(testConnection('token', { ...provider, enabled: false }, model), { code: 2004 });
  await assert.rejects(testConnection('token', provider, { ...model, enabled: false }), { code: 2004 });
  assert.equal(fetch.mock.callCount(), 0);
});

test('超时、未知结果和会话失效时不重复计费请求，不显示原始错误', async (t) => {
  for (const [status, code] of [[504, 2012], [502, 2013], [409, 2003], [403, 1006], [401, 1002]]) {
    const fetch = t.mock.method(globalThis, 'fetch', async () => response(null, status, code));
    await assert.rejects(testConnection('token', provider, model), error => {
      assert.equal(error.code, code);
      assert.doesNotMatch(errorMessage(error), /untrusted/);
      assert.equal(needsSessionCheck(error), code === 1006 || code === 1002);
      if (code === 2012 || code === 2013) assert.match(errorMessage(error), /重复计费/);
      return true;
    });
    assert.equal(fetch.mock.callCount(), 1);
    fetch.mock.restore();
  }
});
