import { readdir, readFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { z } from 'zod';
import type { Candidate } from './catalog.ts';
import type { ExtractedLine } from './extraction.ts';
import { LlmUnavailableError, type LlmClient, type ModelCall } from './llm.ts';

/** One scripted answer: an output (any JSON, valid or not), or a failure, optionally after a delay. */
const FakeAnswer = z.union([
  z.object({ output: z.unknown(), delayMs: z.number().int().nonnegative().optional() }),
  z.object({ error: z.literal('unavailable') }),
]);
export type FakeAnswer = z.infer<typeof FakeAnswer>;

/** Answers in order, one per call; the last one repeats. */
const FakeAnswers = z.array(FakeAnswer).min(1);

/**
 * `extract` answers for the documents that contain `documentContains`, and `match` answers for the
 * lines whose description is `description`. Fixture files in fixtures/llm/ have this shape.
 */
export const FakeFixture = z.object({
  documentContains: z.string().min(1),
  extract: FakeAnswers,
  match: z.array(z.object({ description: z.string().min(1), answers: FakeAnswers })).default([]),
});
export type FakeFixture = z.input<typeof FakeFixture>;

export const FAKE_MODEL = 'fake';
export const FIXTURES_DIR = new URL('../fixtures/llm/', import.meta.url);

/** INTAKE_LLM=fake: answers from fixtures, so tests and drills need no API key (SPEC 6.8). */
export class FakeLlmClient implements LlmClient {
  readonly model = FAKE_MODEL;
  private readonly fixtures: z.output<typeof FakeFixture>[];
  private readonly calls = new Map<FakeAnswer[], number>();

  constructor(fixtures: FakeFixture[]) {
    this.fixtures = fixtures.map((f) => FakeFixture.parse(f));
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
    return this.answer(fixture.extract, signal);
  }

  async match(line: ExtractedLine, _candidates: Candidate[], signal: AbortSignal): Promise<ModelCall> {
    const entry = this.fixtures.flatMap((f) => f.match).find((m) => m.description === line.description);
    if (entry === undefined) throw new LlmUnavailableError(`fake model: no match fixture for "${line.description}"`);
    return this.answer(entry.answers, signal);
  }

  private async answer(answers: FakeAnswer[], signal: AbortSignal): Promise<ModelCall> {
    const call = this.calls.get(answers) ?? 0;
    this.calls.set(answers, call + 1);
    const answer = answers[Math.min(call, answers.length - 1)];
    if (answer === undefined || 'error' in answer) throw new LlmUnavailableError('fake model: unavailable');
    if (answer.delayMs !== undefined) await sleep(answer.delayMs, undefined, { signal });
    signal.throwIfAborted();
    return { output: answer.output, model: FAKE_MODEL };
  }
}
