import assert from 'node:assert/strict';
import { test } from 'node:test';
import { listAgentOptions, listAgents, loadAgent, saveAgent, toggleAgent } from './agent.ts';

const signal = new AbortController().signal;
const option = { id: 'a1', name: '助手', revision: 3 };
const agent = { ...option, modelId: 'm1', version: 5, enabled: true, createdAt: '2026-01-01T00:00:00Z' };
const detail = { ...agent, systemPrompt: '  仅用中文回答\n' };

test('仅管理员获取配置，选用接口不读取系统提示词，拒绝缺失的内容版本', async t => {
  const page = { page: 2, pageSize: 20, total: 21 };
  const data = [{ ...page, list: [option] }, { ...page, list: [agent] }, detail, detail,
    { ...page, list: [{ ...option, revision: null }] }];
  const request = t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: data.shift() }));
  assert.deepEqual(await listAgentOptions(2, signal), { ...page, list: [option] });
  assert.deepEqual(await listAgents(2, signal), { ...page, list: [agent] });
  assert.deepEqual(await loadAgent(agent.id, signal), detail);
  await assert.rejects(loadAgent('a2', signal), { code: 1099 });
  await assert.rejects(listAgentOptions(2, signal), { code: 1099 });
  assert.deepEqual(request.mock.calls.map(({ arguments: [url, init] }) => {
    assert.equal(init.signal, signal);
    return url;
  }), [
    '/api/v1/agent-options?page=2&pageSize=20', '/api/v1/agents?page=2&pageSize=20',
    '/api/v1/agents/a1', '/api/v1/agents/a2', '/api/v1/agent-options?page=2&pageSize=20',
  ]);
});

test('保存只提交配置和编辑版本，启停只提交状态和编辑版本', async t => {
  const request = t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: detail }));
  const data = { name: agent.name, modelId: agent.modelId, systemPrompt: detail.systemPrompt };
  await saveAgent('token', ' 助手 ', data.modelId, data.systemPrompt);
  await saveAgent('token', data.name, data.modelId, data.systemPrompt, detail);
  await toggleAgent('token', detail);
  await toggleAgent('token', { ...detail, version: 6, enabled: false });
  assert.deepEqual(request.mock.calls.map(({ arguments: [url, init] }) => {
    assert.equal(init.headers.get('X-CSRF-TOKEN'), 'token');
    return [url, init.method, JSON.parse(init.body)];
  }), [
    ['/api/v1/agents', 'POST', data],
    ['/api/v1/agents/a1', 'PUT', { ...data, version: 5 }],
    ['/api/v1/agents/a1/status', 'PUT', { version: 5, enabled: false }],
    ['/api/v1/agents/a1/status', 'PUT', { version: 6, enabled: true }],
  ]);
});

test('空白和无效配置不提交', t => {
  const request = t.mock.method(globalThis, 'fetch', () => {});
  for (const [name, model, prompt] of [
    [' ', 'm', '系统提示词'], ['🪷'.repeat(65), 'm', '提示词'], ['名\n称', 'm', '提示词'],
    ['名称', '', '提示词'], ['名称', 'm', ' \n'], ['名称', 'm', '含\0'],
  ]) {
    assert.throws(() => saveAgent('token', name, model, prompt), { code: 3000 });
  }
  assert.equal(request.mock.callCount(), 0);
});

test('绑定必须同时提交库和空间，编辑省略时保留，显式空值才解除', async t => {
  const existing = { ...detail, knowledgeBaseId: 'k1', knowledgeSpaceId: 's1' };
  const mock = t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: existing }));
  assert.deepEqual(await loadAgent('a1', signal), existing);
  const save = (current, binding) => saveAgent('token', agent.name, agent.modelId, detail.systemPrompt, current, binding);
  await save(undefined, { id: 'k1', spaceId: 's1', name: '不发送', version: 1 });
  await save(existing);
  await save(existing, { id: 'k1', spaceId: 's2' });
  await save(existing, null);
  assert.throws(() => save(existing, { id: 'k1' }), { code: 7005 });
  assert.throws(() => save(existing, { spaceId: 's2' }), { code: 7005 });
  const data = { name: agent.name, modelId: agent.modelId, systemPrompt: detail.systemPrompt };
  assert.deepEqual(mock.mock.calls.slice(1).map(call => JSON.parse(call.arguments[1].body)), [
    { ...data, knowledgeBaseId: 'k1', knowledgeSpaceId: 's1' },
    { ...data, version: 5 },
    { ...data, version: 5, knowledgeBaseId: 'k1', knowledgeSpaceId: 's2' },
    { ...data, version: 5, knowledgeBaseId: null, knowledgeSpaceId: null },
  ]);
});
