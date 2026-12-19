// Minimal OpenAI-compatible responses for the disposable Compose browser checks.
import assert from 'node:assert/strict';
import { appendFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';

const [, , host, directory] = process.argv;
assert.equal(process.env.GITHUB_ACTIONS, 'true');
assert.match(host, /^(?:10\.|172\.(?:1[6-9]|2\d|3[01])\.|192\.168\.)[\d.]+$/);
const server = createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = JSON.parse(Buffer.concat(chunks).toString());
  const chat = body.model === 'test-chat' && req.url === '/v1/chat/completions';
  const vector = body.model === 'test-vector' && req.url === '/v1/embeddings';
  if (req.method !== 'POST' || req.headers.authorization || !(chat || vector)) {
    res.writeHead(400).end();
    return;
  }
  appendFileSync(directory + '/requests', body.model + '\n');
  res.setHeader('Content-Type', 'application/json');
  res.end(JSON.stringify(chat ? {
    id: 'check', object: 'chat.completion', created: 1, model: body.model,
    choices: [{ index: 0, message: { role: 'assistant', content: 'OK' }, finish_reason: 'stop' }],
    usage: { prompt_tokens: 2, completion_tokens: 1, total_tokens: 3 },
  } : {
    object: 'list', model: body.model,
    data: [{ object: 'embedding', index: 0, embedding: [0.1, 0.2, 0.3] }],
    usage: { prompt_tokens: 1, total_tokens: 1 },
  }));
});
server.listen(0, host, () => {
  writeFileSync(directory + '/address', `http://${host}:${server.address().port}/v1`);
});
