import type { Page } from './model.ts';
import { PlatformError, request, write } from './platform.ts';

export type AgentOption = { id: string; name: string; revision: number };
export type Agent = AgentOption & { modelId: string; enabled: boolean; version: number; createdAt: string };
export type AgentDetail = Agent & {
  systemPrompt: string; knowledgeBaseId?: string | null; knowledgeSpaceId?: string | null;
};

async function pageOf<T extends AgentOption>(path: string, page: number, signal: AbortSignal) {
  const data = await request<Page<T>>(`/${path}?page=${page}&pageSize=20`, { signal });
  if (!Array.isArray(data?.list) || data.page !== page || data.pageSize !== 20
      || !Number.isSafeInteger(data.total) || data.total < 0
      || data.list.some(row => !row?.id || !row.name || !Number.isSafeInteger(row.revision) || row.revision < 0)) {
    throw new PlatformError(1099);
  }
  return data;
}

export function listAgentOptions(page: number, signal: AbortSignal) {
  return pageOf<AgentOption>('agent-options', page, signal);
}

export function listAgents(page: number, signal: AbortSignal) {
  return pageOf<Agent>('agents', page, signal);
}

export async function loadAgent(id: string, signal: AbortSignal) {
  const agent = await request<AgentDetail>(`/agents/${encodeURIComponent(id)}`, { signal });
  if (agent?.id !== id || !agent.modelId || !agent.systemPrompt || !Number.isSafeInteger(agent.version)
    || Boolean(agent.knowledgeBaseId) !== Boolean(agent.knowledgeSpaceId)) {
    throw new PlatformError(1099);
  }
  return agent;
}

export function saveAgent(token: string, name: string, modelId: string, systemPrompt: string, current?: AgentDetail,
  binding?: { id: string; spaceId: string } | null) {
  name = name.trim();
  if (!name || Array.from(name).length > 64 || /\p{Cc}/u.test(name)
      || !modelId || !systemPrompt.trim() || systemPrompt.includes('\0')) throw new PlatformError(3000);
  if (binding && (!binding.id || !binding.spaceId)) throw new PlatformError(7005);
  const data = {
    name, modelId, systemPrompt,
    ...(binding !== undefined && { knowledgeBaseId: binding?.id ?? null, knowledgeSpaceId: binding?.spaceId ?? null }),
  };
  return current
    ? write<AgentDetail>(`/agents/${encodeURIComponent(current.id)}`, 'PUT', token, { ...data, version: current.version })
    : write<AgentDetail>('/agents', 'POST', token, data);
}

export function toggleAgent(token: string, agent: Agent) {
  return write<Agent>(`/agents/${encodeURIComponent(agent.id)}/status`, 'PUT', token, {
    version: agent.version, enabled: !agent.enabled,
  });
}
