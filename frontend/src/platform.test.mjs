import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  changePassword, createUser, errorMessage, listUsers, login, logout,
  needsSessionCheck, readSession, setUserEnabled, validPassword, validUsername,
} from './platform.ts';

const user = {
  id: '900a84c6-7750-4e4c-bcd9-6c22781a372a',
  username: 'test_user', role: 'USER', mustChangePassword: true,
};
const account = { ...user, enabled: true, createdAt: '2026-01-01T00:00:00Z' };
const signal = new AbortController().signal;

function result(data, status = 200, code = 200) {
  return Response.json({ code, message: 'unexpected server detail', data }, { status });
}

test('登录名只允许规定字符，密码按 Unicode 码点计数并保留空格', () => {
  for (const name of ['A_9', 'x-1', 'a'.repeat(32)]) assert.ok(validUsername(name));
  for (const name of ['a_', 'xxx ', 'x@x', 'a'.repeat(33)]) assert.ok(!validUsername(name));
  assert.ok(!validPassword('🔐'.repeat(14)));
  assert.ok(validPassword(` ${'🔐'.repeat(14)}`));
  assert.ok(validPassword('密'.repeat(128)));
  assert.ok(!validPassword('🔐'.repeat(129)));
});

test('先取令牌再查身份，登录后使用新令牌改密，注销时也提交令牌', async (t) => {
  const replies = [
    result({ token: 'first' }), result(null, 401, 1002), result(user),
    result({ token: 'second' }), result(user), result(null), result(null),
  ];
  const request = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  const guest = await readSession(signal);
  assert.deepEqual(guest, { token: 'first', user: null });
  const pass = '  临时&密码=+🔐 sample  ';
  await login(guest.token, user.username, pass);
  const session = await readSession(signal);
  assert.deepEqual(session, { token: 'second', user });
  await changePassword(session.token, pass, `${pass}新`);
  await logout(session.token);
  const calls = request.mock.calls.map((call) => call.arguments);
  assert.deepEqual(calls.map(([url]) => url), [
    '/api/v1/csrf-tokens/current', '/api/v1/sessions/current', '/api/v1/sessions',
    '/api/v1/csrf-tokens/current', '/api/v1/sessions/current',
    '/api/v1/users/current/change-password', '/api/v1/sessions/current',
  ]);
  for (const [, options] of calls) {
    assert.equal(options.credentials, 'same-origin');
    assert.equal(options.cache, 'no-store');
    assert.equal(options.redirect, 'error');
    if (!options.method) assert.equal(options.signal, signal);
  }
  const signIn = calls[2][1];
  assert.equal(signIn.method, 'POST');
  assert.equal(signIn.headers.get('X-CSRF-TOKEN'), 'first');
  assert.ok(signIn.body instanceof URLSearchParams);
  assert.deepEqual(Object.fromEntries(signIn.body), { username: user.username, password: pass });
  const change = calls[5][1];
  assert.equal(change.method, 'POST');
  assert.equal(change.headers.get('X-CSRF-TOKEN'), 'second');
  assert.equal(change.headers.get('Content-Type'), 'application/json');
  assert.deepEqual(JSON.parse(change.body), { currentPassword: pass, newPassword: `${pass}新` });
  assert.equal(calls[6][1].method, 'DELETE');
  assert.equal(calls[6][1].headers.get('X-CSRF-TOKEN'), 'second');
  assert.equal(calls[6][1].body, undefined);
});

test('账号分页、创建和状态更新只提交契约规定的字段', async (t) => {
  const page = { list: [account], total: 21, page: 2, pageSize: 20 };
  const replies = [result(page), result(account, 201), result({ ...account, enabled: false }),
    result(account), result({ ...page, list: null })];
  const request = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  assert.deepEqual(await listUsers(2, signal), page);
  const initialPassword = 'temporary test value';
  await createUser('token', user.username, initialPassword);
  await setUserEnabled('token', user.id, false);
  await setUserEnabled('token', user.id, true);
  const [[url, options], ...writes] = request.mock.calls.map((call) => call.arguments);
  assert.equal(url, '/api/v1/users?page=2&pageSize=20');
  assert.equal(options.signal, signal);
  const statusPath = `/api/v1/users/${user.id}/status`;
  assert.deepEqual(writes.map(([path, init]) => {
    assert.equal(init.headers.get('X-CSRF-TOKEN'), 'token');
    assert.equal(init.headers.get('Content-Type'), 'application/json');
    return [path, init.method, JSON.parse(init.body)];
  }), [
    ['/api/v1/users', 'POST', { username: user.username, initialPassword }],
    [statusPath, 'PUT', { enabled: false }],
    [statusPath, 'PUT', { enabled: true }],
  ]);
  await assert.rejects(listUsers(2, signal), { code: 1099 });
});

test('令牌失效或会话变更时提示重新检查身份，不重放写请求，不暴露响应原文', async (t) => {
  for (const [status, code, refresh] of [
    [401, 1002, true], [403, 1005, true], [403, 1006, true], [409, 1010, true],
    [401, 1003, false], [403, 1004, false], [409, 1008, false], [429, 1011, false],
    [500, 1099, false],
  ]) {
    const request = t.mock.method(globalThis, 'fetch', async () => result(null, status, code));
    await assert.rejects(setUserEnabled('old', user.id, false), (error) => {
      assert.equal(error.code, code);
      assert.equal(needsSessionCheck(error), refresh);
      assert.doesNotMatch(errorMessage(error), /unexpected server detail/);
      return true;
    });
    assert.equal(request.mock.callCount(), 1);
    request.mock.restore();
  }
});

test('令牌缺失或身份不完整时拒绝进入已登录页面', async (t) => {
  const replies = [result({}), result({ token: 'new' }), result({ ...user, role: 'unknown' })];
  const request = t.mock.method(globalThis, 'fetch', async () => replies.shift());
  await assert.rejects(readSession(signal), { code: 1099 });
  assert.equal(request.mock.callCount(), 1);
  await assert.rejects(readSession(signal), { code: 1099 });
  assert.equal(request.mock.callCount(), 3);
});
