import { PlatformError, request, write } from './platform.ts';
import type { AgentOption } from './agent.ts';

export type Conversation = { id: string; agentId: string; agentName: string; revision: number; createdAt: string };
type Source = { number: number; documentName: string; chunkNo: number };
export type Turn = {
  turnId: string; turnNo: number; clientRequestId: string; userText: string; assistantText: string | null;
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'TIMED_OUT' | 'CANCELLED' | 'INTERRUPTED';
  errorCode: number | null; remoteUnknown: boolean; sources?: Source[];
};
export type HistoryPage<T> = { list: T[]; nextCursor: string | null; hasMore: boolean };

export function createConversation(token: string, agent: AgentOption) {
  return write<Conversation>('/conversations', 'POST', token, { agentId: agent.id, revision: agent.revision });
}

function turns(id: string) {
  return `/conversations/${encodeURIComponent(id)}/turns`;
}

async function history<T>(path: string, cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ limit: '20' });
  if (cursor) query.set('cursor', cursor);
  const data = await request<HistoryPage<T>>(`${path}?${query}`, { signal });
  if (!Array.isArray(data?.list) || data.hasMore !== Boolean(data.nextCursor)) throw new PlatformError(1099);
  return data;
}

export function listConversations(cursor: string | null, signal: AbortSignal) {
  return history<Conversation>('/conversations', cursor, signal);
}

function validSources(turn: Turn) {
  const { sources } = turn;
  if (sources === undefined) return true;
  return Array.isArray(sources) && (!sources.length || turn.status === 'SUCCEEDED')
    && sources.every((item, index) => item?.number === index + 1 && Number.isSafeInteger(item.chunkNo)
      && item.chunkNo > 0 && typeof item.documentName === 'string' && !!item.documentName);
}

export async function listTurns(id: string, cursor: string | null, signal: AbortSignal) {
  const page = await history<Turn>(turns(id), cursor, signal);
  if (!page.list.every(validSources)) throw new PlatformError(1099);
  return page;
}

async function readStream(body: ReadableStream<Uint8Array>, clientRequestId: string,
  userText: string, onText: (value: string) => void) {
  const reader = body.getReader();
  const decoder = new TextDecoder('utf-8', { fatal: true });
  const invalid = new Error('Invalid conversation stream');
  let buffer = '';
  let turn: Turn | undefined;
  try {
    while (true) {
      const { done, value } = await reader.read();
      buffer += decoder.decode(value, { stream: !done });
      const frames = buffer.split(/\r?\n\r?\n/);
      buffer = frames.pop() ?? '';
      for (const frame of frames) {
        if (!frame || frame.startsWith(':')) continue;
        const fields = /^event: ?(\w+)\r?\ndata: ?([^\r\n]+)$/.exec(frame);
        if (!fields) throw invalid;
        const [, event, json] = fields;
        const data = JSON.parse(json);
        if (!turn) {
          if (event !== 'start' || data.clientRequestId !== clientRequestId || !data.turnId
              || !Number.isSafeInteger(data.turnNo) || data.turnNo < 1) throw invalid;
          turn = {
            turnId: data.turnId, turnNo: data.turnNo, clientRequestId, userText,
            assistantText: null, status: 'RUNNING', errorCode: null, remoteUnknown: false,
          };
        } else if (turn.status !== 'RUNNING') {
          throw invalid;
        } else if (event === 'delta' && typeof data.text === 'string') {
          turn.assistantText = (turn.assistantText ?? '') + data.text;
          onText(turn.assistantText);
        } else if (event === 'done' && data.status === 'SUCCEEDED' && turn.assistantText?.trim()) {
          turn.status = 'SUCCEEDED';
          if (data.sources !== undefined) {
            turn.sources = data.sources;
            if (!validSources(turn)) throw invalid;
          }
        } else if (event === 'error' && ['FAILED', 'TIMED_OUT', 'CANCELLED', 'INTERRUPTED'].includes(data.status)
          && Number.isSafeInteger(data.code) && typeof data.remoteUnknown === 'boolean') {
          turn.status = data.status;
          turn.errorCode = data.code;
          turn.remoteUnknown = data.remoteUnknown;
        } else {
          throw invalid;
        }
      }
      if (done) break;
    }
    if (!turn || turn.status === 'RUNNING' || buffer.trim()) throw invalid;
    return turn;
  } catch (reason) {
    await reader.cancel().catch(() => {});
    throw reason;
  } finally {
    reader.releaseLock();
  }
}

export async function sendTurn(token: string, id: string, clientRequestId: string, text: string,
  signal: AbortSignal, pageSignal: AbortSignal, onText: (text: string) => void) {
  if (!text.trim() || text.includes('\0')) throw new PlatformError(4000);
  const path = turns(id);
  try {
    const response = await fetch(`/api/v1${path}`, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store', redirect: 'error', signal,
      headers: {
        'Content-Type': 'application/json', 'X-CSRF-TOKEN': token, Accept: 'text/event-stream, application/json',
      },
      body: JSON.stringify({ clientRequestId, text }),
    });
    const mediaType = response.headers.get('content-type')?.split(';')[0].trim().toLowerCase();
    if (!response.ok && mediaType === 'application/json') {
      const error = await response.json();
      if (Number.isSafeInteger(error?.code)) throw new PlatformError(error.code);
    }
    if (response.status === 200 && mediaType === 'text/event-stream' && response.body) {
      return await readStream(response.body, clientRequestId, text, onText);
    }
    await response.body?.cancel();
  } catch (reason) {
    if (reason instanceof PlatformError && reason.code !== 4002) throw reason;
  }
  // A stopped stream can still commit. Never repeat the POST or trust a partial client result.
  pageSignal.throwIfAborted();
  const turn = await request<Turn>(`${path}/${encodeURIComponent(clientRequestId)}`, { signal: pageSignal });
  if (turn?.clientRequestId !== clientRequestId || turn.userText !== text) throw new PlatformError(4002);
  if (!validSources(turn)) throw new PlatformError(1099);
  return turn;
}
