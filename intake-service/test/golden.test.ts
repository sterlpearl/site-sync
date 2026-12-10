import { readFile } from 'node:fs/promises';
import { beforeAll, describe, expect, it } from 'vitest';
import { caseFile, GENERATED_CASES, generateGolden, readCatalog, SEED } from '../evals/generate.ts';
import { GOLDEN_DIR, GoldenCase, readGolden } from '../evals/golden.ts';

describe('golden set', () => {
  let cases: GoldenCase[];
  let skus: Set<string>;

  beforeAll(async () => {
    cases = await readGolden();
    skus = new Set(readCatalog().map((item) => item.sku));
  });

  it('every committed file matches the format', () => {
    expect(cases.length).toBeGreaterThanOrEqual(GENERATED_CASES);
  });

  it('the committed generated cases are exactly what the seeded generator writes', async () => {
    const generated = generateGolden(readCatalog(), SEED);
    expect(generated).toHaveLength(GENERATED_CASES);
    for (const c of generated) {
      expect(await readFile(new URL(`${c.id}.json`, GOLDEN_DIR), 'utf8'), c.id).toBe(caseFile(c));
    }
    expect(cases.filter((c) => c.source === 'generated').map((c) => c.id)).toEqual(generated.map((c) => c.id));
  });

  it('is deterministic for a seed, and another seed gives other documents', () => {
    const catalog = readCatalog();
    expect(generateGolden(catalog, 7, 5)).toEqual(generateGolden(catalog, 7, 5));
    expect(generateGolden(catalog, 8, 5)).not.toEqual(generateGolden(catalog, 7, 5));
  });

  it('expects only catalog SKUs, with positive whole quantities', () => {
    for (const c of cases) {
      for (const line of c.expected) {
        if (line.sku === null) continue;
        expect(skus.has(line.sku), `${c.id}: ${line.sku}`).toBe(true);
        expect(Number.isInteger(line.quantity) && (line.quantity ?? 0) > 0, `${c.id}: ${line.rawText}`).toBe(true);
      }
    }
  });

  it('gives the fields as written for every generated line, consistent with its quantity', () => {
    const catalog = new Map(readCatalog().map((item) => [item.sku, item]));
    for (const c of cases.filter((g) => g.source === 'generated')) {
      for (const line of c.expected) {
        expect(line.fields, `${c.id}: ${line.rawText}`).toBeDefined();
        const item = line.sku === null ? undefined : catalog.get(line.sku);
        if (item === undefined || line.fields === undefined) continue;
        // The quantity is the count, times the case's size for cases, times 12 for dozens.
        const per = line.fields.unit === 'case' ? item.packSize : line.fields.unit === 'dozen' ? 12 : 1;
        expect(line.fields.count * per, `${c.id}: ${line.rawText}`).toBe(line.quantity);
      }
    }
  });

  it('has a mix of the cases the spec asks for', () => {
    const generated = cases.filter((c) => c.source === 'generated');
    const lines = generated.flatMap((c) => c.expected);
    const texts = generated.map((c) => c.text);
    const share = (n: number, of: number): number => n / of;

    expect(share(lines.filter((l) => l.sku === null).length, lines.length)).toBeGreaterThan(0.05);
    expect(texts.filter((t) => /^(Freight|Shipping & handling|Delivery charge) /m.test(t)).length).toBeGreaterThan(10);
    expect(texts.filter((t) => /^(Tax|VAT|Sales tax) /m.test(t)).length).toBeGreaterThan(10);
    expect(texts.filter((t) => /^Total /m.test(t)).length).toBeGreaterThan(5);
    // Pack-size phrasings and case counts, so quantities aren't always the count as written.
    for (const phrasing of [/\(case\/\d+\)/, /\d+ct\b/, /\bdozen\b|\bdoz\b|\bdz\b/, /\bcases of \d+/, /\bcs\b/]) {
      expect(lines.some((l) => phrasing.test(l.rawText)), String(phrasing)).toBe(true);
    }
    expect(lines.filter((l) => l.sku !== null && !l.rawText.includes(String(l.quantity))).length).toBeGreaterThan(30);
    expect(generated.filter((c) => c.siteId === 'site-a').length).toBe(generated.length / 2);
  });

  it('refuses a case whose expected line is not a line of its text', () => {
    const bad = { id: 'hand-001', source: 'hand-written', siteId: 'site-a', text: 'PACKING SLIP\n2 x Item', expected: [{ rawText: '2 x Other', sku: null, quantity: null }] };
    expect(GoldenCase.safeParse(bad).success).toBe(false);
    expect(GoldenCase.safeParse({ ...bad, expected: [{ rawText: '2 x Item', sku: null, quantity: null }] }).success).toBe(true);
    expect(GoldenCase.safeParse({ ...bad, expected: [{ rawText: '2 x Item', sku: 'SKU-1', quantity: null }] }).success).toBe(false);
  });
});
