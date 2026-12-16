export type Identity = {
  id: string;
  username: string;
  role: 'ADMIN' | 'USER';
  mustChangePassword: boolean;
};

export type Session = { token: string; user: Identity | null };
export type Account = Identity & { enabled: boolean; createdAt: string };
export type UserPage = { list: Account[]; page: number; pageSize: number; total: number };

const messages: Record<number, string> = {
  1000: '请检查输入的内容。',
  1001: '当前密码不正确。',
  1002: '登录已过期，请重新登录。',
  1003: '登录失败，请检查登录名和密码，或联系管理员。',
  1004: '没有执行此操作的权限。',
  1005: '请先修改临时密码。',
  1006: '登录状态已变化，请重试。',
  1007: '找不到该账号，请刷新列表。',
  1008: '登录名已被使用，请更换。',
  1009: '账号已发生变化，请刷新后重试。',
  1010: '已登录，请先退出当前账号。',
  1011: '操作过于频繁，请稍后再试。',
};

export class PlatformError extends Error {
  readonly code: number;

  constructor(code: number) {
    super(messages[code] ?? '请求失败，请稍后再试。');
    this.code = code;
  }
}

export function errorMessage(error: unknown) {
  return error instanceof PlatformError
    ? error.message
    : '未能确认操作结果，请检查网络并刷新页面。';
}

export function needsSessionCheck(error: unknown) {
  return error instanceof PlatformError && [1002, 1005, 1006, 1010].includes(error.code);
}

export function validUsername(value: string) {
  return /^[a-zA-Z0-9_-]{3,32}$/.test(value);
}

export function validPassword(value: string) {
  const length = Array.from(value).length;
  return length >= 15 && length <= 128;
}

async function request<T>(path: string, options: RequestInit): Promise<T> {
  const response = await fetch(`/api/v1${path}`, {
    credentials: 'same-origin',
    cache: 'no-store',
    redirect: 'error',
    ...options,
  });
  const result = await response.json();
  if (!response.ok || result?.code !== 200 || !('data' in result)) {
    throw new PlatformError(result?.code);
  }
  return result.data;
}

// Fetch the token first so both reads use the same session cookie.
export async function readSession(signal: AbortSignal): Promise<Session> {
  const { token } = await request<{ token: string }>('/csrf-tokens/current', { signal });
  if (!token || typeof token !== 'string') throw new PlatformError(1099);
  try {
    const user = await request<Identity>('/sessions/current', { signal });
    if (!user?.id || !user.username || !['ADMIN', 'USER'].includes(user.role)
      || typeof user.mustChangePassword !== 'boolean') throw new PlatformError(1099);
    return { user, token };
  } catch (error) {
    if (error instanceof PlatformError && error.code === 1002) return { user: null, token };
    throw error;
  }
}

function write(path: string, method: 'POST' | 'PUT' | 'DELETE', token: string, data?: object) {
  const headers = new Headers({ 'X-CSRF-TOKEN': token });
  if (data && !(data instanceof URLSearchParams)) headers.set('Content-Type', 'application/json');
  return request(path, {
    method,
    headers,
    body: data instanceof URLSearchParams ? data : JSON.stringify(data),
  });
}

export function login(token: string, username: string, password: string) {
  return write('/sessions', 'POST', token, new URLSearchParams({ username, password }));
}

export function logout(token: string) {
  return write('/sessions/current', 'DELETE', token);
}

export function changePassword(token: string, currentPassword: string, newPassword: string) {
  return write('/users/current/change-password', 'POST', token, { currentPassword, newPassword });
}

export async function listUsers(page: number, signal: AbortSignal) {
  const result = await request<UserPage>(`/users?page=${page}&pageSize=20`, { signal });
  if (!Array.isArray(result?.list) || result.page !== page || result.pageSize !== 20
      || !Number.isSafeInteger(result.total) || result.total < 0) throw new PlatformError(1099);
  return result;
}

export function createUser(token: string, username: string, initialPassword: string) {
  return write('/users', 'POST', token, { username, initialPassword });
}

export function setUserEnabled(token: string, id: string, enabled: boolean) {
  return write(`/users/${encodeURIComponent(id)}/status`, 'PUT', token, { enabled });
}
