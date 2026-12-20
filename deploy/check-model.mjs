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
  const streaming = chat && body.stream === true;
  appendFileSync(directory + '/requests', streaming ? 'stream\n' : body.model + '\n');
  if (streaming) {
    const event = (delta, finish_reason) => res.write('data: ' + JSON.stringify({
      id: 'check', object: 'chat.completion.chunk', created: 1, model: body.model,
      choices: [{ index: 0, delta, finish_reason }],
    }) + '\n\n');
    res.setHeader('Content-Type', 'text/event-stream');
    if (body.messages.at(-1).content === '停止测试') {
      event({ role: 'assistant', content: '保留部分回复' });
      // Keep writing until Chrome stops the stream and the application closes this exact request.
      const pulse = setInterval(() => event({ content: '。' }), 125);
      const timeout = setTimeout(() => res.end(), 30_000);
      res.once('close', () => {
        clearInterval(pulse);
        clearTimeout(timeout);
      });
    } else {
      event({ role: 'assistant', content: '模拟回复' });
      event({ content: '🌏<em>纯文本</em>' });
      event({}, 'stop');
      res.end('data: [DONE]\n\n');
    }
    return;
  }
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
