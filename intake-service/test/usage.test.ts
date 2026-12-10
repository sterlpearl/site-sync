import { describe, expect, it } from 'vitest';
import { UsageRecorder, type LlmClient, type ModelCall, type TokenUsage } from '../src/llm.ts';

/** Answers in order, each from a model with some usage (or none). */
function scripted(answers: { model: string; usage?: TokenUsage }[]): LlmClient {
  let call = 0;
  const next = async (): Promise<ModelCall> => {
    const answer = answers[call++];
    if (answer === undefined) throw new Error('no more answers');
    return { output: {}, model: answer.model, ...(answer.usage === undefined ? {} : { usage: answer.usage }) };
  };
  return { model: 'asked', extract: next, match: next };
}

const tokens = (input: number, output: number): TokenUsage => ({ inputTokens: input, outputTokens: output, cacheWriteTokens: 0, cacheReadTokens: 1 });
const line = { rawText: 'x', description: 'x', count: '1', unit: 'each', packSize: null };

describe('UsageRecorder', () => {
  it("totals a document's tokens per model that answered, in order of first answer", async () => {
    const recorder = new UsageRecorder(scripted([
      { model: 'claude-sonnet-5-5', usage: tokens(100, 20) },
      { model: 'claude-sonnet-5', usage: tokens(50, 5) },
      { model: 'claude-sonnet-5-5', usage: tokens(30, 4) },
    ]));
    const signal = AbortSignal.timeout(1_000);
    await recorder.extract('doc', signal);
    await recorder.match(line, [], signal);
    await recorder.match(line, [], signal);

    expect(recorder.model).toBe('asked');
    expect(recorder.usage()).toEqual([
      { model: 'claude-sonnet-5-5', calls: 2, inputTokens: 130, outputTokens: 24, cacheWriteTokens: 0, cacheReadTokens: 2 },
      { model: 'claude-sonnet-5', calls: 1, inputTokens: 50, outputTokens: 5, cacheWriteTokens: 0, cacheReadTokens: 1 },
    ]);
  });

  it('reports no usage at all if any answer came without it, rather than an undercount', async () => {
    const recorder = new UsageRecorder(scripted([{ model: 'a', usage: tokens(1, 1) }, { model: 'fake' }]));
    await recorder.extract('doc', AbortSignal.timeout(1_000));
    await recorder.extract('doc', AbortSignal.timeout(1_000));
    expect(recorder.usage()).toBeNull();
  });
});
