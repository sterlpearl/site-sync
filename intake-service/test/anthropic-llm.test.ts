import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http';
import type { AddressInfo } from 'node:net';
import Anthropic from '@anthropic-ai/sdk';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { AnthropicLlmClient } from '../src/anthropic-llm.ts';
import { LlmUnavailableError } from '../src/llm.ts';

// The real client against a local stand-in for the Messages API: no network, no key. It checks the
// request intake sends and how answers and failures come back. Only the evals call the real model.
describe('AnthropicLlmClient', () => {
  let server: Server;
  let llm: AnthropicLlmClient;
  let requests: { headers: IncomingMessage['headers']; body: Record<string, unknown> }[];
  let reply: (res: ServerResponse) => void;

  beforeAll(async () => {
    server = createServer((req, res) => {
      let data = '';
      req.on('data', (chunk: Buffer) => (data += chunk.toString()));
      req.on('end', () => {
        requests.push({ headers: req.headers, body: JSON.parse(data) as Record<string, unknown> });
        reply(res);
      });
    });
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address() as AddressInfo;
    llm = new AnthropicLlmClient(new Anthropic({ apiKey: 'test-key', baseURL: `http://127.0.0.1:${port}`, maxRetries: 0 }), 'claude-sonnet-5-5');
  });

  afterAll(() => new Promise<void>((resolve) => server.close(() => resolve())));

  beforeEach(() => {
    requests = [];
  });

  function message(fields: Record<string, unknown>): (res: ServerResponse) => void {
    return (res) => {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(
        JSON.stringify({
          id: 'msg_1',
          type: 'message',
          role: 'assistant',
          model: 'claude-sonnet-5-5',
          content: [],
          stop_reason: 'end_turn',
          stop_details: null,
          usage: { input_tokens: 1, output_tokens: 1 },
          ...fields,
        }),
      );
    };
  }

  it('asks for structured output with the document in tags, and parses the answer', async () => {
    reply = message({ content: [{ type: 'text', text: '{"lines":[]}' }] });
    const call = await llm.extract('PACKING SLIP 1', AbortSignal.timeout(5_000));
    expect(call).toEqual({ output: { lines: [] }, model: 'claude-sonnet-5-5', usage: { inputTokens: 1, outputTokens: 1, cacheWriteTokens: 0, cacheReadTokens: 0 } });

    const [request] = requests;
    expect(request?.body).toMatchObject({
      model: 'claude-sonnet-5-5',
      fallbacks: 'default',
      output_config: { effort: 'low', format: { type: 'json_schema' } },
      messages: [{ role: 'user', content: '<document>\nPACKING SLIP 1\n</document>' }],
    });
    expect(request?.headers['anthropic-beta']).toContain('server-side-fallback-2026-07-01');
  });

  it('sends a match as the line and its candidates in JSON, with the match prompt and schema', async () => {
    reply = message({ content: [{ type: 'text', text: '{"sku":"SKU-84","confidence":0.9}' }] });
    const line = { rawText: '6 rl tape clr', description: 'tape clr', count: '6', unit: 'rl', packSize: null };
    const candidates = [{ sku: 'SKU-84', description: 'Packing tape, clear, 48 mm x 100 m', unit: 'roll', packSize: 36, distance: 0.1 }];
    const call = await llm.match(line, candidates, AbortSignal.timeout(5_000));
    expect(call).toEqual({ output: { sku: 'SKU-84', confidence: 0.9 }, model: 'claude-sonnet-5-5', usage: { inputTokens: 1, outputTokens: 1, cacheWriteTokens: 0, cacheReadTokens: 0 } });

    const body = requests[0]?.body;
    expect(body).toMatchObject({ fallbacks: 'default', output_config: { effort: 'low', format: { type: 'json_schema' } } });
    expect(body?.['system']).toContain('match one line');
    const messages = body?.['messages'] as { content: string }[];
    expect(JSON.parse(messages[0]?.content ?? '')).toEqual({
      line: { rawText: '6 rl tape clr', description: 'tape clr', unit: 'rl', packSize: null },
      candidates: [{ sku: 'SKU-84', description: 'Packing tape, clear, 48 mm x 100 m', unit: 'roll', unitsPerCase: 36 }],
    });
  });

  it('reports the model that answered, which may be a fallback', async () => {
    reply = message({ model: 'claude-sonnet-5', content: [{ type: 'text', text: '{"lines":[]}' }] });
    expect((await llm.extract('doc', AbortSignal.timeout(5_000))).model).toBe('claude-sonnet-5');
  });

  it('reports the tokens billed, cache reads and writes included, for the evals to price', async () => {
    reply = message({
      content: [{ type: 'text', text: '{"lines":[]}' }],
      usage: { input_tokens: 120, output_tokens: 45, cache_creation_input_tokens: 300, cache_read_input_tokens: 900 },
    });
    expect((await llm.extract('doc', AbortSignal.timeout(5_000))).usage).toEqual({
      inputTokens: 120,
      outputTokens: 45,
      cacheWriteTokens: 300,
      cacheReadTokens: 900,
    });
  });

  it('passes text that is not JSON through, for validation to refuse', async () => {
    reply = message({ content: [{ type: 'text', text: 'Here are the lines:' }] });
    expect((await llm.extract('doc', AbortSignal.timeout(5_000))).output).toBe('Here are the lines:');
  });

  it('treats a refusal as unavailable', async () => {
    reply = message({ stop_reason: 'refusal', stop_details: { type: 'refusal', category: null, explanation: null } });
    await expect(llm.extract('doc', AbortSignal.timeout(5_000))).rejects.toBeInstanceOf(LlmUnavailableError);
  });

  it.each([429, 500, 529])('treats HTTP %i as unavailable', async (status) => {
    reply = (res) => {
      res.writeHead(status, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ type: 'error', error: { type: 'overloaded_error', message: 'busy' } }));
    };
    await expect(llm.extract('doc', AbortSignal.timeout(5_000))).rejects.toBeInstanceOf(LlmUnavailableError);
  });

  it('stops when the signal aborts', async () => {
    reply = (res) => setTimeout(() => message({ content: [{ type: 'text', text: '{"lines":[]}' }] })(res), 2_000);
    await expect(llm.extract('doc', AbortSignal.timeout(100))).rejects.not.toBeInstanceOf(LlmUnavailableError);
  });
});
