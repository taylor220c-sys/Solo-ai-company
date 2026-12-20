import type { HistoryPage } from './conversation.ts';
import { listModels, type Page } from './model.ts';
import { PlatformError, request, write } from './platform.ts';

export type KnowledgeBase = {
  id: string; name: string; embeddingModelId: string; spaceId: string; dimension: number | null;
  metric: 'COSINE'; enabled: boolean; state: 'READY' | 'REBUILDING' | 'BLOCKED'; version: number; createdAt: string;
};
export type KnowledgeDocument = {
  id: string; baseId: string; fileName: string; byteCount: number | null; createdAt: string;
  state: 'UPLOADING' | 'PENDING' | 'READY' | 'FAILED' | 'INTERRUPTED';
};
export type KnowledgeTask = {
  id: string; baseId: string; documentId: string | null; kind: 'IMPORT' | 'REBUILD';
  status: 'UPLOADING' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'INTERRUPTED' | 'TIMED_OUT';
  documentCount: number; chunkCount: number; inputTokens: number | null; errorCode: number | null;
  remoteUnknown: boolean; createdAt: string; startedAt: string | null; finishedAt: string | null; durationMs: number | null;
};

const path = '/knowledge-bases';
function basePath(id: string) {
  return `${path}/${encodeURIComponent(id)}`;
}

async function list<T>(url: string, page: number, signal: AbortSignal) {
  const data = await request<Page<T>>(`${url}?page=${page}&pageSize=20`, { signal });
  if (!Array.isArray(data?.list) || data.page !== page || data.pageSize !== 20
      || !Number.isSafeInteger(data.total) || data.total < 0) throw new PlatformError(1099);
  return data;
}

export async function listBases(page: number, signal: AbortSignal) {
  const data = await list<KnowledgeBase>(path, page, signal);
  if (data.list.some(b => !b?.id || !b.name || !b.embeddingModelId || !b.spaceId
    || !Number.isSafeInteger(b.version) || b.version < 0 || typeof b.enabled !== 'boolean'
    || !['READY', 'REBUILDING', 'BLOCKED'].includes(b.state))) throw new PlatformError(1099);
  return data;
}

export async function embeddingChoices(providerId: string, page: number, signal: AbortSignal, boundId?: string) {
  const data = await listModels(providerId, page, signal);
  const list = data.list.filter(item => item.kind === 'EMBEDDING' && (!boundId || item.id === boundId))
    .map(item => ({ id: item.id, name: item.remoteModel, enabled: item.enabled }));
  return { ...data, list };
}

export function createBase(token: string, name: string, embeddingModelId: string) {
  name = name.trim();
  if (!name || Array.from(name).length > 64 || /\p{Cc}/u.test(name) || !embeddingModelId) throw new PlatformError(7000);
  return write<KnowledgeBase>(path, 'POST', token, { name, embeddingModelId });
}

export function toggleBase(token: string, base: KnowledgeBase) {
  return write<KnowledgeBase>(`${basePath(base.id)}/status`, 'PUT', token, {
    version: base.version, enabled: !base.enabled,
  });
}

export function rebuildBase(token: string, base: KnowledgeBase, embeddingModelId: string) {
  if (!embeddingModelId) throw new PlatformError(7000);
  return write<KnowledgeTask>(`${basePath(base.id)}/rebuild`, 'POST', token, { version: base.version, embeddingModelId });
}

export async function listDocuments(id: string, page: number, signal: AbortSignal) {
  const data = await list<KnowledgeDocument>(`${basePath(id)}/documents`, page, signal);
  if (data.list.some(doc => !doc?.id || doc.baseId !== id || !doc.fileName
    || !['UPLOADING', 'PENDING', 'READY', 'FAILED', 'INTERRUPTED'].includes(doc.state))) throw new PlatformError(1099);
  return data;
}

export function uploadDocument(token: string, base: KnowledgeBase, file: File) {
  if (!file?.size || !/\.(txt|md)$/i.test(file.name) || /[\\/\p{Cc}]/u.test(file.name)
    || Array.from(file.name).length > 128) throw new PlatformError(7001);
  const body = new FormData();
  body.set('file', file);
  body.set('version', String(base.version));
  return request<KnowledgeTask>(`${basePath(base.id)}/documents`, {
    method: 'POST', headers: new Headers({ 'X-CSRF-TOKEN': token }), body,
  });
}

function documentPath(base: KnowledgeBase, doc: KnowledgeDocument) {
  if (doc.baseId !== base.id) throw new PlatformError(7003);
  return `${basePath(base.id)}/documents/${encodeURIComponent(doc.id)}`;
}

export function retryDocument(token: string, base: KnowledgeBase, doc: KnowledgeDocument) {
  return write<KnowledgeTask>(`${documentPath(base, doc)}/retry`, 'POST', token, { version: base.version });
}

export function removeDocument(token: string, base: KnowledgeBase, doc: KnowledgeDocument) {
  return write<null>(`${documentPath(base, doc)}?version=${base.version}`, 'DELETE', token);
}

export async function listTasks(id: string, cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ limit: '20' });
  if (cursor) query.set('cursor', cursor);
  const data = await request<HistoryPage<KnowledgeTask>>(`${basePath(id)}/tasks?${query}`, { signal });
  if (!Array.isArray(data?.list) || data.hasMore !== Boolean(data.nextCursor)
    || data.list.some(task => !task?.id || task.baseId !== id || !['IMPORT', 'REBUILD'].includes(task.kind)
      || !['UPLOADING', 'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'INTERRUPTED', 'TIMED_OUT'].includes(task.status))) {
    throw new PlatformError(1099);
  }
  return data;
}
