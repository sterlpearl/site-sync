import { describe, expect, it } from 'vitest';
import type { Candidate } from '../src/catalog.ts';
import { ModelBudget, type ExtractedLine } from '../src/extraction.ts';
import { FakeLlmClient, type FakeAnswer } from '../src/fake-llm.ts';
import { matchLine } from '../src/matching.ts';

const LINE: ExtractedLine = { rawText: '6 roll Packing tape clr 48mm', description: 'Packing tape clr 48mm', count: '6', unit: 'roll', packSize: null };
const CANDIDATES: Candidate[] = [
  { sku: 'SKU-84', description: 'Packing tape, clear, 48 mm x 100 m', unit: 'roll', packSize: 36, distance: 0.1 },
  { sku: 'SKU-85', description: 'Packing tape, brown, 48 mm x 100 m', unit: 'roll', packSize: 36, distance: 0.15 },
];

function fake(...answers: FakeAnswer[]): FakeLlmClient {
  return new FakeLlmClient([{ documentContains: 'unused', extract: [{ error: 'unavailable' }], match: [{ description: LINE.description, answers }] }]);
}

function match(llm: FakeLlmClient, budgetMs = 60_000) {
  return matchLine(llm, LINE, CANDIDATES, new ModelBudget(budgetMs));
}

describe('matchLine', () => {
  it('returns a pick from the candidates with its confidence', async () => {
    expect(await match(fake({ output: { sku: 'SKU-84', confidence: 0.95 } }))).toEqual({
      status: 'matched', sku: 'SKU-84', confidence: 0.95, model: 'fake', attempts: 1,
    });
  });

  it('accepts no match', async () => {
    expect(await match(fake({ output: { sku: null, confidence: 0.8 } }))).toMatchObject({ status: 'matched', sku: null });
  });

  it('retries a SKU that is not one of the candidates, since IDs come from code', async () => {
    const result = await match(fake({ output: { sku: 'SKU-999', confidence: 0.99 } }, { output: { sku: 'SKU-84', confidence: 0.9 } }));
    expect(result).toMatchObject({ status: 'matched', sku: 'SKU-84', attempts: 2 });
  });

  it('sends the line to review after two invalid answers', async () => {
    const result = await match(fake({ output: { sku: 'SKU-84', confidence: 1.5 } }));
    expect(result).toMatchObject({ status: 'review', reason: 'invalid-output', model: 'fake', attempts: 2 });
  });

  it('sends the line to review when the model is unavailable, without a retry', async () => {
    expect(await match(fake({ error: 'unavailable' }))).toMatchObject({ status: 'review', reason: 'unavailable', attempts: 1 });
  });

  it('sends the line to review when the budget runs out', async () => {
    const result = await match(fake({ output: { sku: 'SKU-84', confidence: 0.9 }, delayMs: 5_000 }), 100);
    expect(result).toMatchObject({ status: 'review', reason: 'timeout', attempts: 1 });
  });
});
