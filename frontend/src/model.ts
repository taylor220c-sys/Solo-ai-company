import { PlatformError, request, write } from './platform.ts';

type Config = { id: string; enabled: boolean; version: number; createdAt: string };
export type Provider = Config & {
  name: string; baseUrl: string; authType: 'BEARER' | 'NONE'; hasCredential: boolean;
};
export type Model = Config & {
  providerId: string; remoteModel: string; kind: 'CHAT' | 'EMBEDDING';
};
export type Page<T> = { list: T[]; total: number; page: number; pageSize: number };
export type TestResult = {
  requestId: string; durationMs: number; attempts: number;
  inputTokens: number | null; outputTokens: number | null; dimension: number | null;
};

function count(value: number) {
  return Number.isSafeInteger(value) && value >= 0;
}

async function list<T extends Config>(path: string, page: number, signal: AbortSignal) {
  const data = await request<Page<T>>(path, { signal });
  if (!Array.isArray(data?.list) || data.page !== page || data.pageSize !== 20 || !count(data.total)
    || data.list.some(row => !row?.id || !count(row.version) || typeof row.enabled !== 'boolean')) {
    throw new PlatformError(1099);
  }
  return data;
}

export function listProviders(page: number, signal: AbortSignal) {
  return list<Provider>(`/model-providers?page=${page}&pageSize=20`, page, signal);
}

export async function listModels(providerId: string, page: number, signal: AbortSignal) {
  const query = new URLSearchParams({ providerId, page: String(page), pageSize: '20' });
  const data = await list<Model>(`/models?${query}`, page, signal);
  if (data.list.some(model => model.providerId !== providerId)) throw new PlatformError(1099);
  return data;
}

function text(value: string, maxLength: number) {
  return !!value.trim() && Array.from(value).length <= maxLength
    && !Array.from(value).some(c => c < ' ' || c === '\u007f');
}

function key(value: string) {
  if (!/^[!-~]+$/.test(value)) throw new PlatformError(2000);
  return value;
}

export function createProvider(token: string, name: string, baseUrl: string,
  authType: Provider['authType'], apiKey = '') {
  name = name.trim();
  baseUrl = baseUrl.trim();
  if (!text(name, 64) || !/^https?:\/\//.test(baseUrl) || !URL.canParse(baseUrl)
    || /[\\@?#%\s]/.test(baseUrl) || /\/\.{1,2}(?:\/|$)/.test(baseUrl)) {
    throw new PlatformError(2000);
  }
  if (authType === 'NONE') {
    if (!/^https?:\/\/(?:[\d.]+|\[[\da-fA-F:]+\]):\d+(?:\/|$)/.test(baseUrl)) {
      throw new PlatformError(2000);
    }
    return write<Provider>('/model-providers', 'POST', token, { name, baseUrl, authType });
  }
  if (authType !== 'BEARER' || !baseUrl.startsWith('https://')) throw new PlatformError(2000);
  return write<Provider>('/model-providers', 'POST', token, { name, baseUrl, authType, apiKey: key(apiKey) });
}

export function replaceCredential(token: string, provider: Provider, apiKey: string) {
  if (provider.authType !== 'BEARER') throw new PlatformError(2000);
  return write(`/model-providers/${encodeURIComponent(provider.id)}/credential`, 'PUT',
    token, { version: provider.version, apiKey: key(apiKey) });
}

export function createModel(token: string, providerId: string, remoteModel: string, kind: Model['kind']) {
  remoteModel = remoteModel.trim();
  if (!text(remoteModel, 256) || !['CHAT', 'EMBEDDING'].includes(kind)) throw new PlatformError(2000);
  return write('/models', 'POST', token, { providerId, remoteModel, kind });
}

export function changeStatus(token: string, item: Provider | Model) {
  const path = 'providerId' in item ? 'models' : 'model-providers';
  return write(`/${path}/${encodeURIComponent(item.id)}/status`, 'PUT',
    token, { version: item.version, enabled: !item.enabled });
}

export async function testConnection(token: string, provider: Provider, model: Model) {
  if (provider.id !== model.providerId) throw new PlatformError(2000);
  if (!provider.enabled || !model.enabled) throw new PlatformError(2004);
  const result = await write<TestResult>(`/models/${encodeURIComponent(model.id)}/test-connection`,
    'POST', token, { version: model.version, providerVersion: provider.version });
  if (!result?.requestId || !count(result.durationMs) || !count(result.attempts) || !result.attempts
    || [result.inputTokens, result.outputTokens, result.dimension].some(v => v !== null && !count(v))) {
    throw new PlatformError(1099);
  }
  return result;
}
