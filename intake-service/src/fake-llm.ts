import { readdir, readFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { z } from 'zod';
import { LlmUnavailableError, type LlmClient, type ModelCall } from './llm.ts';

/** One scripted answer: an output (any JSON, valid or not), or a failure, optionally after a delay. */
const FakeAnswer = z.union([
  z.object({ output: z.unknown(), delayMs: z.number().int().nonnegative().optional() }),
  z.object({ error: z.literal('unavailable') }),
]);
export type FakeAnswer = z.infer<typeof FakeAnswer>;

/**
 * Answers for the documents that contain `documentContains`, in order, one per call; the last one
 * repeats. Fixture files in fixtures/llm/ have this shape.
 */
export const FakeFixture = z.object({
  documentContains: z.string().min(1),
  extract: z.array(FakeAnswer).min(1),
});
export type FakeFixture = z.infer<typeof FakeFixture>;

export const FAKE_MODEL = 'fake';
export const FIXTURES_DIR = new URL('../fixtures/llm/', import.meta.url);

/** INTAKE_LLM=fake: answers from fixtures, so tests and drills need no API key (SPEC 6.8). */
export class FakeLlmClient implements LlmClient {
  private readonly fixtures: FakeFixture[];
  private readonly calls = new Map<FakeFixture, number>();

  constructor(fixtures: FakeFixture[]) {
    this.fixtures = fixtures;
  }

  static async fromDirectory(dir: URL = FIXTURES_DIR): Promise<FakeLlmClient> {
    const files = (await readdir(dir)).filter((name) => name.endsWith('.json')).sort();
    const fixtures = await Promise.all(
      files.map(async (name) => FakeFixture.parse(JSON.parse(await readFile(new URL(name, dir), 'utf8')))),
    );
    return new FakeLlmClient(fixtures);
  }

  async extract(documentText: string, signal: AbortSignal): Promise<ModelCall> {
    const fixture = this.fixtures.find((f) => documentText.includes(f.documentContains));
    if (fixture === undefined) throw new LlmUnavailableError('fake model: no fixture for this document');
    const call = this.calls.get(fixture) ?? 0;
    this.calls.set(fixture, call + 1);
    const answer = fixture.extract[Math.min(call, fixture.extract.length - 1)];
    if (answer === undefined || 'error' in answer) throw new LlmUnavailableError('fake model: unavailable');
    if (answer.delayMs !== undefined) await sleep(answer.delayMs, undefined, { signal });
    signal.throwIfAborted();
    return { output: answer.output, model: FAKE_MODEL };
  }
}
