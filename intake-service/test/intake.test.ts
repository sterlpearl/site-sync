import { PostgreSqlContainer, type StartedPostgreSqlContainer } from '@testcontainers/postgresql';
import type pg from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { readCatalog, seedCatalog } from '../src/catalog.ts';
import { createPool, migrate } from '../src/db.ts';
import { Embedder } from '../src/embeddings.ts';
import { ModelBudget } from '../src/extraction.ts';
import { FakeLlmClient, type FakeFixture } from '../src/fake-llm.ts';
import { decide, processDocument, PROMPT_VERSION, type ProcessedDocument } from '../src/intake.ts';

const THRESHOLD = 0.9;

const DOCUMENT = `PACKING SLIP PS-M83
Ship to: Site A

4 box Nitrile gloves, powder-free, medium
5 rl Packing tape clr 48mm x 100m
6 roll Shiping lables thermal 100x100
2 cases of 12 Chem resist gloves nitrile 330mm med
1 Office chair, ergonomic, mesh back
Freight 12.50`;

const LINES = [
  { rawText: '4 box Nitrile gloves, powder-free, medium', description: 'Nitrile gloves, powder-free, medium', count: '4', unit: 'box', packSize: null },
  { rawText: '5 rl Packing tape clr 48mm x 100m', description: 'Packing tape clr 48mm x 100m', count: '5', unit: 'rl', packSize: null },
  { rawText: '6 roll Shiping lables thermal 100x100', description: 'Shiping lables thermal 100x100', count: '6', unit: 'roll', packSize: null },
  { rawText: '2 cases of 12 Chem resist gloves nitrile 330mm med', description: 'Chem resist gloves nitrile 330mm med', count: '2', unit: 'cases', packSize: '12' },
  { rawText: '1 Office chair, ergonomic, mesh back', description: 'Office chair, ergonomic, mesh back', count: '1', unit: 'each', packSize: null },
];

function picks(choices: [description: string, sku: string | null, confidence: number][]) {
  return choices.map(([description, sku, confidence]) => ({ description, answers: [{ output: { sku, confidence } }] }));
}

const MATCHES = picks([
  ['Nitrile gloves, powder-free, medium', 'SKU-75', 0.98],
  ['Packing tape clr 48mm x 100m', 'SKU-84', 0.95],
  ['Shiping lables thermal 100x100', 'SKU-12', 0.93],
  ['Chem resist gloves nitrile 330mm med', 'SKU-5', 0.92],
  ['Office chair, ergonomic, mesh back', null, 0.9],
]);

const FIXTURE: FakeFixture = { documentContains: 'PS-M83', extract: [{ output: { lines: LINES } }], match: MATCHES };

describe('processDocument', () => {
  let container: StartedPostgreSqlContainer;
  let pool: pg.Pool;
  let embedder: Embedder;

  beforeAll(async () => {
    let catalog;
    [container, embedder, catalog] = await Promise.all([
      new PostgreSqlContainer('pgvector/pgvector:pg16').start(),
      Embedder.load(),
      readCatalog(),
    ]);
    await migrate(container.getConnectionUri());
    pool = createPool(container.getConnectionUri());
    await seedCatalog(pool, embedder, catalog);
  });

  afterAll(async () => {
    await pool?.end();
    await embedder?.dispose();
    await container?.stop();
  });

  function run(fixture: FakeFixture, budget?: ModelBudget): Promise<ProcessedDocument> {
    return processDocument({ pool, embedder, llm: new FakeLlmClient([fixture]) }, DOCUMENT, THRESHOLD, budget);
  }

  function line(result: ProcessedDocument, lineNo: number) {
    const found = result.lines.find((l) => l.lineNo === lineNo);
    if (found === undefined) throw new Error(`no line ${lineNo}`);
    return { ...found, candidateSkus: found.candidates.map((c) => c.sku) };
  }

  // M8.3's done-when: an exact match, an abbreviation, a typo, "2 cases of 12" becoming 24, and a line
  // with no catalog SKU going to REVIEW with no match. The candidates come from the real embeddings and
  // pgvector; only the model's pick is faked.
  describe('M8.3 done-when', () => {
    let result: ProcessedDocument;
    beforeAll(async () => {
      result = await run(FIXTURE);
    });

    it('records the model and both prompt versions', () => {
      expect(result.models).toEqual(['fake']);
      expect(result.promptVersion).toBe(PROMPT_VERSION);
      expect(result.lines.map((l) => l.lineNo)).toEqual([1, 2, 3, 4, 5]);
    });

    it('matches an exact description', () => {
      expect(line(result, 1)).toMatchObject({ candidateSkus: expect.arrayContaining(['SKU-75']), matchedSku: 'SKU-75', quantity: 4, decision: 'AUTO', reviewReason: null });
      expect(line(result, 1).candidateSkus[0]).toBe('SKU-75');
      expect(line(result, 1).candidates).toHaveLength(5);
    });

    it('matches an abbreviation', () => {
      expect(line(result, 2)).toMatchObject({ candidateSkus: expect.arrayContaining(['SKU-84']), matchedSku: 'SKU-84', quantity: 5, decision: 'AUTO' });
    });

    it('matches through typos', () => {
      expect(line(result, 3)).toMatchObject({ candidateSkus: expect.arrayContaining(['SKU-12']), matchedSku: 'SKU-12', quantity: 6, decision: 'AUTO' });
    });

    it('computes 2 cases of 12 as 24', () => {
      expect(line(result, 4)).toMatchObject({ candidateSkus: expect.arrayContaining(['SKU-5']), matchedSku: 'SKU-5', quantity: 24, decision: 'AUTO' });
    });

    it('sends a line with no catalog SKU to review, with no match', () => {
      expect(line(result, 5)).toMatchObject({
        matchedSku: null, quantity: null, confidence: 0.9, decision: 'REVIEW', reviewReason: 'no catalog SKU matches',
      });
      expect(line(result, 5).candidates).toHaveLength(5);
    });
  });

  it('sends a confident pick below the threshold to review', async () => {
    const match = [...picks([['Nitrile gloves, powder-free, medium', 'SKU-75', 0.89]]), ...MATCHES.slice(1)];
    const result = await run({ ...FIXTURE, match });
    expect(line(result, 1)).toMatchObject({ matchedSku: 'SKU-75', quantity: 4, confidence: 0.89, decision: 'REVIEW', reviewReason: 'confidence 0.89 is below 0.9' });
  });

  it('sends a line whose quantity does not compute to review, keeping the match', async () => {
    const lines = LINES.map((l, i) => (i === 3 ? { ...l, packSize: '24' } : l));
    const result = await run({ ...FIXTURE, extract: [{ output: { lines } }] });
    expect(line(result, 4)).toMatchObject({
      matchedSku: 'SKU-5', quantity: null, decision: 'REVIEW', reviewReason: "quantity: the line's case holds 24, the catalog's holds 12",
    });
  });

  it('sends every line to review when the model is unavailable for extraction', async () => {
    const result = await run({ ...FIXTURE, extract: [{ error: 'unavailable' }] });
    expect(result.lines).toHaveLength(DOCUMENT.split('\n').filter((l) => l.trim() !== '').length);
    expect(result.lines.every((l) => l.decision === 'REVIEW' && l.extracted === null && l.matchedSku === null)).toBe(true);
    expect(result.lines[0]?.reviewReason).toBe('extraction: unavailable');
  });

  it('sends every line to review when the model is unavailable for matching', async () => {
    const result = await run({ ...FIXTURE, match: [] });
    expect(result.lines).toHaveLength(5);
    for (const l of result.lines) {
      expect(l).toMatchObject({ matchedSku: null, confidence: null, quantity: null, decision: 'REVIEW', reviewReason: 'match: unavailable' });
      expect(l.candidates).toHaveLength(5);
    }
  });

  it('shares one budget across extraction and matching', async () => {
    const slow = MATCHES.map((m) => ({ ...m, answers: [{ output: { sku: null, confidence: 0.9 }, delayMs: 5_000 }] }));
    const result = await run({ ...FIXTURE, extract: [{ output: { lines: LINES }, delayMs: 200 }], match: slow }, new ModelBudget(400));
    expect(result.lines.map((l) => l.reviewReason)).toEqual(Array(5).fill('match: timeout'));
  });

  it('makes both lines of the drill document READY automatically', async () => {
    const llm = await FakeLlmClient.fromDirectory();
    const result = await processDocument({ pool, embedder, llm }, 'PACKING SLIP PS-DRILL-001\n...', THRESHOLD);
    expect(result.lines.map((l) => [l.matchedSku, l.quantity, l.decision])).toEqual([
      ['SKU-75', 20, 'AUTO'],
      ['SKU-84', 6, 'AUTO'],
    ]);
  });
});

describe('decide', () => {
  const ok = { ok: true as const };
  it.each([
  [{ matched: true, confidence: 0.9, quantity: ok }, 'AUTO'],
  [{ matched: true, confidence: 0.95, quantity: ok }, 'AUTO'],
  [{ matched: true, confidence: 0.899, quantity: ok }, 'REVIEW'],
  [{ matched: false, confidence: 0.99, quantity: null }, 'REVIEW'],
  [{ matched: true, confidence: 0.99, quantity: { ok: false as const, reason: 'x' } }, 'REVIEW'],
  ])('%j is %s', (input, expected) => {
    expect(decide(input, 0.9).decision).toBe(expected);
  });
});
