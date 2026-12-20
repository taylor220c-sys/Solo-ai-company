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
  2000: '请检查配置，确认服务地址与部署者批准的地址完全一致。',
  2001: '找不到该连接或模型，请刷新列表。',
  2002: '连接名称或同一用途的模型标识已存在。',
  2003: '配置已更改，请刷新列表后核对。',
  2004: '连接或模型已停用，请先恢复。',
  2005: '当前调用已满，请稍后再试。',
  2006: '供应商暂时限制了请求频率，请稍后再试。',
  2007: '主密钥不可用，请联系部署者检查配置。',
  2008: '供应商拒绝了请求，请检查密钥和权限。',
  2009: '供应商额度不足，请先检查账户余额或用量上限。',
  2010: '请确认模型标识、用途和服务协议是否匹配。',
  2011: '供应商服务暂时不可用。',
  2012: '请求超时，供应商可能已处理。请先核实用量，避免重复计费。',
  2013: '连接中断，无法确认调用结果。请先核实用量，避免重复计费。',
  3000: '请输入有效的 Agent 名称、聊天模型和系统提示词。',
  3001: '找不到该 Agent，请刷新列表。',
  3002: '该名称已被使用，请更换。',
  3003: '配置已修改，请刷新列表后重新编辑。',
  3004: 'Agent 或聊天模型当前不可用，请联系管理员。',
  3005: '模型、系统提示词或知识库绑定已变更，请新建会话。',
  3006: '供应商暂时限制了请求频率，请稍后再试。',
  3007: '模型凭据暂时不可用，请联系部署者。',
  3008: '供应商拒绝了请求，请联系管理员检查权限。',
  3009: '供应商额度不足，请联系管理员。',
  3010: '模型输入或回复无效，请核对问题长度和模型配置。',
  3011: '模型服务暂时不可用。',
  3012: '连接中断，远端结果未知。',
  4000: '请检查消息内容和长度。',
  4001: '暂未找到记录，请刷新会话核对，避免重复发送。',
  4002: '请求号已使用，请刷新会话核对。',
  4003: '该会话还有一条消息正在生成，请刷新记录。',
  4004: '当前生成任务已满，请稍后再试。',
  4005: '生成超时。',
  4006: '已停止生成。',
  4007: '服务重启，生成已中断。',
  4008: '提交的内容过长，请缩短后再试。',
  4009: '回复已超过长度限制，仅保留部分内容。',
  7000: '请检查知识库名称和所选模型。',
  7001: '文档无效或内容过长。请检查文件名、格式和 UTF-8 编码，必要时拆分文件。',
  7002: '上传过大，请拆分文件后再试。',
  7003: '找不到该知识库或文档，请刷新列表。',
  7004: '知识库名称已被使用，请更换。',
  7005: '知识库已更新，请刷新后重试。重建后需由管理员重新绑定 Agent。',
  7006: '该库已有任务在处理，请稍后刷新。',
  7007: '知识库或向量模型暂不可用，请联系管理员。',
  7008: '知识库中未找到可用资料，本轮未调用聊天模型。',
  7009: '文档任务已满，请稍后再试。',
  7010: '无法读写原件，请核对文件存储。未保存完整的文档需重新上传。',
  7011: '向量无效或维度已变化，请核对向量模型。',
  7012: '任务已超时，请先核对用量再决定是否重试。',
  7013: '服务重启，任务已中断。请核对记录后手动重试或重建。',
  7014: '提交人的授权已失效，请重新登录后核对任务。',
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

export async function request<T>(path: string, options: RequestInit): Promise<T> {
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

export function write<T>(path: string, method: 'POST' | 'PUT' | 'DELETE', token: string, data?: object) {
  const headers = new Headers({ 'X-CSRF-TOKEN': token });
  if (data && !(data instanceof URLSearchParams)) headers.set('Content-Type', 'application/json');
  return request<T>(path, {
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
