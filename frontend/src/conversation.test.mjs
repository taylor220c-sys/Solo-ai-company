import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createConversation, listConversations, listTurns, sendTurn } from './conversation.ts';
import { errorMessage } from './platform.ts';

const clientRequestId = '97bf59d8-9195-4f32-b538-8aefac245ef0';
const userText = ' 私人问题！\n ';
const start = { turnId: 't1', turnNo: 1, clientRequestId };
const turn = { ...start, userText, assistantText: '收到', status: 'CANCELLED', errorCode: 4006, remoteUnknown: true };
const page = new AbortController().signal;
const path = '/api/v1/conversations/c1/turns';
const frame = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
const first = frame('start', start);
const delta = frame('delta', { text: turn.assistantText });
const done = frame('done', { status: 'SUCCEEDED' });

function stream(text, size, cancel) {
  const data = new TextEncoder().encode(text);
  return new Response(new ReadableStream({
    start(c) {
      for (let i = 0; i < data.length; i += size) c.enqueue(data.subarray(i, i + size));
      if (!cancel) c.close();
    },
    cancel,
  }), { headers: { 'Content-Type': 'text/event-stream; charset=UTF-8' } });
}

function send(onText = () => {}, signal = page, pageSignal = page) {
  return sendTurn('csrf', 'c1', clientRequestId, userText, signal, pageSignal, onText);
}

test('逐字节、跨帧和多事件合并均保留中文、表情、换行及纯文本，心跳不写入回复', async (t) => {
  const suffix = '\n✨🪷\r\n<script>示例</script>';
  const events = [first, delta, ': ping\n\n', frame('delta', { text: suffix }), done].join('');
  for (const size of [1, 7, 128, 2048]) {
    const request = t.mock.method(globalThis, 'fetch', async () => stream(
      size % 2 ? events : events.replaceAll('\n', '\r\n'), size,
    ));
    const seen = [];
    const result = await send(value => seen.push(value));
    assert.deepEqual(seen, [turn.assistantText, turn.assistantText + suffix]);
    assert.deepEqual(result, { ...turn, assistantText: seen[1], status: 'SUCCEEDED', errorCode: null, remoteUnknown: false });
    assert.equal(request.mock.callCount(), 1);
    const [url, options] = request.mock.calls[0].arguments;
    assert.equal(url, path);
    assert.equal(options.method, 'POST');
    assert.equal(options.signal, page);
    assert.equal(options.headers['X-CSRF-TOKEN'], 'csrf');
    assert.equal(options.headers['Content-Type'], 'application/json');
    assert.equal(options.credentials, 'same-origin');
    assert.equal(options.cache, 'no-store');
    assert.equal(options.redirect, 'error');
    assert.deepEqual(JSON.parse(options.body), { clientRequestId, text: userText });
    request.mock.restore();
  }
});

test('流中错误保留已生成部分，开流前错误沿用 JSON 业务码，不显示原始错误', async (t) => {
  const error = { status: turn.status, code: 4006, remoteUnknown: true, message: 'untrusted' };
  const replies = [stream(first + delta + frame('error', error), 64),
    Response.json({ code: 3005, message: 'untrusted', data: null }, { status: 409 })];
  const request = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  assert.deepEqual(await send(), turn);
  await assert.rejects(send(), e => e.code === 3005 && !errorMessage(e).includes('untrusted'));
  assert.equal(request.mock.callCount(), 2);
});

test('停止、缺少结束事件和错误事件顺序仅按请求号核对，不重复发送', async (t) => {
  for (const failure of ['stop', 'eof', 'malformed', 'duplicate', 'wrong order', 'before start']) {
    const stop = new AbortController();
    let cancelled = false;
    const request = t.mock.method(globalThis, 'fetch', async (url, options) => {
      if (url !== path) {
        assert.equal(url, `${path}/${clientRequestId}`);
        assert.equal(options.signal, page);
        assert.equal(options.method, undefined);
        if (['malformed', 'wrong order'].includes(failure)) assert.ok(cancelled);
        return Response.json({ data: turn, code: 200 });
      }
      const { signal } = options;
      if (failure === 'duplicate') return Response.json({ code: 4002, data: null }, { status: 409 });
      if (failure === 'before start') {
        stop.abort();
        signal.throwIfAborted();
      }
      if (failure === 'stop') {
        return new Response(new ReadableStream({
          start(c) {
            signal.addEventListener('abort', () => c.error(signal.reason), { once: true });
            c.enqueue(new TextEncoder().encode(first + delta));
          },
        }), { headers: { 'Content-Type': 'text/event-stream' } });
      }
      if (failure === 'eof') return stream(first + delta, 7);
      return stream(failure === 'malformed' ? 'event: start\ndata: invalid\n\n' : delta, 7,
        () => { cancelled = true; });
    });
    const result = await send(() => { if (failure === 'stop') stop.abort(); }, stop.signal);
    if (failure === 'stop') assert.ok(stop.signal.aborted);
    assert.deepEqual(result, turn);
    assert.equal(request.mock.callCount(), 2);
    request.mock.restore();
  }
});

test('离开页面后不核对私人内容，查询时未找到或同号异文不当作成功', async (t) => {
  const replies = [stream('', 1), stream('', 1), Response.json({ code: 4001 }, { status: 404 }),
    stream('', 1), Response.json({ code: 200, data: { ...turn, userText: '另一条问题' } })];
  const request = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  await assert.rejects(send(undefined, page, AbortSignal.abort()), { name: 'AbortError' });
  assert.equal(request.mock.callCount(), 1);
  await assert.rejects(send(), { code: 4001 });
  await assert.rejects(send(), { code: 4002 });
  assert.equal(request.mock.callCount(), 5);
});

test('新会话只提交 Agent ID 与内容版本，读取历史按游标分页', async (t) => {
  const history = { list: [turn], hasMore: true, nextCursor: 'a+b=' };
  const request = t.mock.method(globalThis, 'fetch', async () => Response.json({ code: 200, data: history }));
  await createConversation('token', { id: 'a1', revision: 2, name: '测试', ownerId: 'ignored' });
  await listConversations(null, page);
  assert.deepEqual(await listTurns('c1', history.nextCursor, page), history);
  const calls = request.mock.calls.map(c => c.arguments);
  assert.deepEqual(JSON.parse(calls[0][1].body), { agentId: 'a1', revision: 2 });
  assert.deepEqual(calls.map(([url]) => url), [
    '/api/v1/conversations', '/api/v1/conversations?limit=20', `${path}?limit=20&cursor=a%2Bb%3D`,
  ]);
});

test('只按完成事件和本人历史中的真实顺序显示出处，断线核对保留出处', async t => {
  const sources = [
    { number: 1, documentName: '<em>资料</em>.md', chunkNo: 9 },
    { number: 2, documentName: '中文🌏.txt', chunkNo: 1 },
  ];
  const success = { ...turn, status: 'SUCCEEDED', errorCode: null, remoteUnknown: false, sources };
  const history = { list: [success], hasMore: false, nextCursor: null };
  const replies = [
    stream(first + delta + frame('done', { status: 'SUCCEEDED', sources }), 1),
    Response.json({ code: 200, data: history }),
    stream(first + delta, 7), Response.json({ code: 200, data: success }),
    Response.json({ code: 200, data: { ...history, list: [{ ...turn, sources }] } }),
  ];
  const mock = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  assert.deepEqual(await send(), success);
  assert.deepEqual(await listTurns('c1', null, page), history);
  assert.deepEqual(await send(), success);
  await assert.rejects(listTurns('c1', null, page), { code: 1099 });
  assert.equal(mock.mock.callCount(), 5);
});

test('无命中与普通回复分开呈现，忽略错误中的伪造出处，不重复提交', async t => {
  const error = { status: 'FAILED', code: 7008, remoteUnknown: false, sources: [{ number: 1 }] };
  const mock = t.mock.method(globalThis, 'fetch', async () => stream(first + frame('error', error), 7));
  const result = await send();
  assert.equal(result.status, 'FAILED');
  assert.equal(result.errorCode, 7008);
  assert.equal(result.assistantText, null);
  assert.equal(result.sources, undefined);
  assert.equal(mock.mock.callCount(), 1);
});

test('完成事件的出处编号无效时只读取已保存的结果', async t => {
  const source = { number: 1, documentName: '文档.md', chunkNo: 1 };
  const saved = { ...turn, status: 'SUCCEEDED', errorCode: null, remoteUnknown: false, sources: [source] };
  const done = frame('done', { status: 'SUCCEEDED', sources: [{ ...source, number: 2 }] });
  const replies = [stream(first + delta + done, 7), Response.json({ code: 200, data: saved })];
  const mock = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  assert.deepEqual(await send(), saved);
  assert.deepEqual(mock.mock.calls.map(call => call.arguments[0]), [path, `${path}/${clientRequestId}`]);
});
