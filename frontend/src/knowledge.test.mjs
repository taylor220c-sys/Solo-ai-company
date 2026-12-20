import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  createBase, embeddingChoices, listBases, listDocuments, listTasks, rebuildBase, removeDocument, retryDocument,
  toggleBase, uploadDocument,
} from './knowledge.ts';
import { errorMessage, PlatformError } from './platform.ts';

const signal = new AbortController().signal;
const path = '/api/v1/knowledge-bases';
const base = {
  id: 'k1', name: '团队手册', enabled: true, state: 'READY', version: 3, embeddingModelId: 'e1', spaceId: 's1',
};
const doc = { id: 'd1', baseId: base.id, fileName: '产品.md', byteCount: 123, state: 'FAILED' };
const task = { id: 't1', baseId: base.id, documentId: doc.id, kind: 'IMPORT', status: 'QUEUED' };
const page = { page: 2, pageSize: 20, total: 21 };

function replies(t, ...data) {
  return t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: data.shift() }));
}

test('管理列表按页，任务按游标，不提交用户身份，拒绝串库数据', async t => {
  const bases = { ...page, list: [base] };
  const documents = { ...page, list: [doc] };
  const tasks = { list: [task], nextCursor: 't1', hasMore: true };
  const mock = replies(t, bases, documents, tasks, documents, tasks, { ...page, list: [{ ...base, spaceId: null }] });
  assert.deepEqual(await listBases(2, signal), bases);
  assert.deepEqual(await listDocuments(base.id, 2, signal), documents);
  assert.deepEqual(await listTasks(base.id, 'a+b=', signal), tasks);
  assert.deepEqual(mock.mock.calls.map(({ arguments: [url, options] }) => {
    assert.equal(options.signal, signal);
    return url;
  }), [`${path}?page=2&pageSize=20`, `${path}/k1/documents?page=2&pageSize=20`, `${path}/k1/tasks?limit=20&cursor=a%2Bb%3D`]);
  await assert.rejects(listDocuments('other', 2, signal), { code: 1099 });
  await assert.rejects(listTasks('other', null, signal), { code: 1099 });
  await assert.rejects(listBases(2, signal), { code: 1099 });
});

test('向量模型选项匹配目标连接、用途与已绑定的精确模型 ID', async t => {
  const item = { id: 'e1', enabled: true, version: 0, providerId: 'p1', remoteModel: '通用', kind: 'EMBEDDING' };
  const models = { ...page, list: [item, { ...item, id: 'e2' }, { ...item, id: 'chat', kind: 'CHAT' }] };
  replies(t, models, models, models, models);
  assert.deepEqual((await embeddingChoices('p1', 2, signal)).list.map(m => m.id), ['e1', 'e2']);
  assert.deepEqual((await embeddingChoices('p1', 2, signal, 'e1')).list, [{ id: 'e1', name: '通用', enabled: true }]);
  assert.deepEqual((await embeddingChoices('p1', 2, signal, 'e3')).list, []);
  await assert.rejects(embeddingChoices('p2', 2, signal, 'e1'), { code: 1099 });
});

test('创建、启停、重建、重试及移除只提交约定字段，所有更新使用库版本', async t => {
  const mock = replies(t, base, base, task, task, null);
  await createBase('token', ' 团队手册 ', 'e1');
  await toggleBase('token', base);
  await rebuildBase('token', base, 'e2');
  await retryDocument('token', base, doc);
  await removeDocument('token', base, doc);
  assert.deepEqual(mock.mock.calls.map(({ arguments: [url, options] }) => {
    assert.equal(options.headers.get('X-CSRF-TOKEN'), 'token');
    return [url, options.method, options.body && JSON.parse(options.body)];
  }), [
    [path, 'POST', { name: base.name, embeddingModelId: 'e1' }],
    [`${path}/k1/status`, 'PUT', { version: 3, enabled: false }],
    [`${path}/k1/rebuild`, 'POST', { version: 3, embeddingModelId: 'e2' }],
    [`${path}/k1/documents/d1/retry`, 'POST', { version: 3 }],
    [`${path}/k1/documents/d1?version=3`, 'DELETE', undefined],
  ]);
});

test('上传单个原始文件和库版本，保留浏览器生成的分隔符，202 只表示受理', async t => {
  const mock = t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: task }, { status: 202 }));
  const file = new File(['文档内容🌏'], doc.fileName);
  assert.deepEqual(await uploadDocument('token', base, file), task);
  const [url, options] = mock.mock.calls[0].arguments;
  assert.equal(url, `${path}/k1/documents`);
  assert.equal(options.method, 'POST');
  assert.equal(options.headers.get('X-CSRF-TOKEN'), 'token');
  assert.equal(options.headers.has('Content-Type'), false);
  assert.equal(options.credentials, 'same-origin');
  assert.ok(options.body instanceof FormData);
  assert.deepEqual([...options.body.keys()], ['file', 'version']);
  assert.equal(options.body.get('version'), '3');
  assert.equal(options.body.get('file').name, doc.fileName);
  assert.equal(await options.body.get('file').text(), '文档内容🌏');
});

test('拦截明显无效的文件、库名和跨库操作，不显示服务器原始错误', async t => {
  const mock = t.mock.method(globalThis, 'fetch', async () =>
    Response.json({ code: 7002, message: 'untrusted' }, { status: 413 }));
  for (const name of [' ', '🌏'.repeat(65), '含\n换行']) {
    assert.throws(() => createBase('token', name, 'e1'), { code: 7000 });
  }
  for (const name of ['a.pdf', 'a.md.exe', 'dir/file.md', 'dir\\file.md', 'a\ntest.md', `${'🌏'.repeat(126)}.md`]) {
    assert.throws(() => uploadDocument('token', base, new File(['text'], name)), { code: 7001 });
  }
  assert.throws(() => uploadDocument('token', base, new File([], 'empty.md')), { code: 7001 });
  assert.throws(() => removeDocument('token', base, { ...doc, baseId: 'other' }), { code: 7003 });
  assert.equal(mock.mock.callCount(), 0);
  await assert.rejects(uploadDocument('token', base, new File(['text'], 'doc.txt')),
    error => error.code === 7002 && !errorMessage(error).includes('untrusted'));
  assert.equal(mock.mock.callCount(), 1);
  const messages = Array.from({ length: 15 }, (_, i) => errorMessage(new PlatformError(7000 + i)));
  assert.equal(new Set(messages).size, 15);
  assert.ok(!messages.includes(errorMessage(new PlatformError(1099))));
});
