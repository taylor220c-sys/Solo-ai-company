export type Health = 'ready' | 'unavailable' | 'unknown';

export async function readHealth(signal: AbortSignal): Promise<Health> {
  const response = await fetch('/actuator/health', { signal, cache: 'no-store' });
  if (!response.ok && response.status !== 503) return 'unknown';

  const body = await response.json();
  if (response.ok && body?.status === 'UP') return 'ready';
  if (body?.status === 'DOWN' || body?.status === 'OUT_OF_SERVICE') {
    return 'unavailable';
  }
  return 'unknown';
}
