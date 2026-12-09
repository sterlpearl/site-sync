import { describe, expect, it } from 'vitest';
import { extractLines, ModelBudget, type Extraction } from '../src/extraction.ts';
import { FakeLlmClient, type FakeAnswer } from '../src/fake-llm.ts';

const DOCUMENT = `PACKING SLIP PS-1001
Ship to: Site A

2 case Nitrile gloves, powder-free, medium (case/10)
6 roll Packing tape, clear, 48 mm x 100 m
Freight 12.50`;

const VALID = {
  lines: [
    { rawText: '2 case Nitrile gloves, powder-free, medium (case/10)', description: 'Nitrile gloves, powder-free, medium', count: '2', unit: 'case', packSize: '10' },
    { rawText: '6 roll Packing tape, clear, 48 mm x 100 m', description: 'Packing tape, clear, 48 mm x 100 m', count: '6', unit: 'roll', packSize: null },
  ],
};
const INVALID = { lines: [{ rawText: '2 case Nitrile gloves', description: 'Nitrile gloves', count: 2, unit: 'case' }] };

function fake(...answers: FakeAnswer[]): FakeLlmClient {
  return new FakeLlmClient([{ documentContains: 'PS-1001', extract: answers }]);
}

function extract(llm: FakeLlmClient, budgetMs = 60_000): Promise<Extraction> {
  return extractLines(llm, DOCUMENT, new ModelBudget(budgetMs));
}

const REVIEW_LINES = [
  { rawText: 'PACKING SLIP PS-1001' },
  { rawText: 'Ship to: Site A' },
  { rawText: '2 case Nitrile gloves, powder-free, medium (case/10)' },
  { rawText: '6 roll Packing tape, clear, 48 mm x 100 m' },
  { rawText: 'Freight 12.50' },
];

// M8.2's done-when: valid output, invalid then valid, invalid twice (REVIEW), and a timeout (REVIEW).
describe('extractLines', () => {
  it('returns the lines from valid output', async () => {
    expect(await extract(fake({ output: VALID }))).toEqual({ status: 'extracted', lines: VALID.lines, model: 'fake', attempts: 1 });
  });

  it('retries once after invalid output', async () => {
    expect(await extract(fake({ output: INVALID }, { output: VALID }))).toEqual({
      status: 'extracted',
      lines: VALID.lines,
      model: 'fake',
      attempts: 2,
    });
  });

  it('sends every line to review after invalid output twice', async () => {
    const result = await extract(fake({ output: INVALID }, { output: 'not json at all' }));
    expect(result).toMatchObject({ status: 'review', reason: 'invalid-output', lines: REVIEW_LINES, model: 'fake', attempts: 2 });
  });

  it('sends every line to review when the model runs past the budget', async () => {
    const started = Date.now();
    const result = await extract(fake({ output: VALID, delayMs: 5_000 }), 100);
    expect(result).toMatchObject({ status: 'review', reason: 'timeout', lines: REVIEW_LINES, attempts: 1 });
    expect(Date.now() - started).toBeLessThan(2_000);
  });

  it('gives a retry only the budget that is left', async () => {
    const result = await extract(fake({ output: INVALID, delayMs: 150 }, { output: VALID, delayMs: 150 }), 200);
    expect(result).toMatchObject({ status: 'review', reason: 'timeout', attempts: 2 });
  });

  it('sends every line to review when the model is unavailable, without retrying', async () => {
    const result = await extract(fake({ error: 'unavailable' }, { output: VALID }));
    expect(result).toMatchObject({ status: 'review', reason: 'unavailable', lines: REVIEW_LINES, model: null, attempts: 1 });
  });

  it.each([
    ['a blank count', { ...VALID.lines[0], count: ' ' }],
    ['a blank description', { ...VALID.lines[0], description: '' }],
    ['a blank pack size', { ...VALID.lines[0], packSize: '' }],
    ['a missing unit', { rawText: 'x', description: 'x', count: '1', packSize: null }],
  ])('counts %s as invalid output', async (_what, line) => {
    const result = await extract(fake({ output: { lines: [line] } }));
    expect(result).toMatchObject({ status: 'review', reason: 'invalid-output', attempts: 2 });
  });

  it('accepts a document with no item lines', async () => {
    expect(await extract(fake({ output: { lines: [] } }))).toMatchObject({ status: 'extracted', lines: [] });
  });
});

describe('FakeLlmClient', () => {
  it('loads the fixture files', async () => {
    const llm = await FakeLlmClient.fromDirectory();
    const result = await extractLines(llm, 'PACKING SLIP PS-DRILL-001\n2 case gloves', new ModelBudget(1_000));
    expect(result).toMatchObject({ status: 'extracted', model: 'fake' });
  });

  it('is unavailable for a document it has no fixture for', async () => {
    const result = await extractLines(fake({ output: VALID }), 'some other document', new ModelBudget(1_000));
    expect(result).toMatchObject({ status: 'review', reason: 'unavailable' });
  });
});
