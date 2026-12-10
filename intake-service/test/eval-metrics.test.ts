import { describe, expect, it } from 'vitest';
import type { GoldenCase } from '../evals/golden.ts';
import {
  checkGates,
  extractionMetrics,
  gradeCase,
  metricsAt,
  recommendThreshold,
  SWEEP,
  type Baseline,
  type GradedLine,
  type ThresholdMetrics,
} from '../evals/metrics.ts';
import { callCost } from '../evals/pricing.ts';
import type { ProcessedDocument, ProcessedLine } from '../src/intake.ts';

const GOLDEN: GoldenCase = {
  id: 'gen-900',
  source: 'generated',
  siteId: 'site-a',
  text: 'PACKING SLIP PS-1\n\n2 cs Nitrile gloves medium (case/10)\n3 x Office chair\n5 rl Packing tape clear  @ 4.10\nFreight 12.50',
  expected: [
    { rawText: '2 cs Nitrile gloves medium (case/10)', sku: 'SKU-75', quantity: 20, fields: { count: 2, unit: 'case', packSize: 10 } },
    { rawText: '3 x Office chair', sku: null, quantity: null, fields: { count: 3, unit: 'each', packSize: null } },
    { rawText: '5 rl Packing tape clear  @ 4.10', sku: 'SKU-84', quantity: 5 },
  ],
};

function line(rawText: string, fields: Partial<ProcessedLine> = {}): ProcessedLine {
  return {
    lineNo: 1,
    rawText,
    extracted: { rawText, description: rawText, count: '1', unit: 'each', packSize: null },
    candidates: [],
    matchedSku: null,
    confidence: null,
    quantity: null,
    decision: 'REVIEW',
    reviewReason: 'test',
    ...fields,
  };
}

function doc(lines: ProcessedLine[]): ProcessedDocument {
  return { models: ['test'], promptVersion: 'test', lines };
}

function graded(fields: Partial<GradedLine>): GradedLine {
  return {
    caseId: 'c',
    rawText: 'x',
    expected: { rawText: 'x', sku: 'SKU-1', quantity: 1 },
    produced: true,
    found: true,
    fields: null,
    eligible: false,
    confidence: null,
    matchedSku: null,
    quantity: null,
    correct: false,
    ...fields,
  };
}

describe('gradeCase', () => {
  it('pairs lines by text, ignoring case and spacing, and by containment when the model drops a price', () => {
    const result = gradeCase(
      GOLDEN,
      doc([
        line('2 CS nitrile gloves medium   (case/10)', {
          extracted: { rawText: '', description: 'Nitrile gloves medium', count: '2', unit: 'cs', packSize: 'case/10' },
          matchedSku: 'SKU-75',
          quantity: 20,
          confidence: 0.97,
          decision: 'AUTO',
        }),
        line('3 x Office chair', { extracted: { rawText: '', description: 'Office chair', count: 'three', unit: 'each', packSize: '1' } }),
        line('5 rl Packing tape clear', { matchedSku: 'SKU-84', quantity: 6, confidence: 0.99, decision: 'AUTO' }),
      ]),
    );
    expect(result.map((l) => [l.rawText, l.produced, l.correct])).toEqual([
      ['2 cs Nitrile gloves medium (case/10)', true, true],
      ['3 x Office chair', true, false],
      // Paired by containment, but READY with the wrong quantity.
      ['5 rl Packing tape clear  @ 4.10', true, false],
    ]);
    expect(result[0]?.fields).toEqual({ count: true, unit: true, packSize: true });
    // "three" is 3, but a pack size of "1" where the line states none is wrong.
    expect(result[1]?.fields).toEqual({ count: true, unit: true, packSize: false });
    // No expected fields: not graded on them.
    expect(result[2]?.fields).toBeNull();
  });

  it('adds lines intake produced that are not expected, and marks expected lines it missed', () => {
    const result = gradeCase(GOLDEN, doc([line('Freight 12.50', { matchedSku: 'SKU-9', quantity: 1, confidence: 0.9, decision: 'AUTO' })]));
    expect(result).toHaveLength(4);
    expect(result.slice(0, 3).every((l) => !l.produced && !l.found)).toBe(true);
    expect(result[3]).toMatchObject({ rawText: 'Freight 12.50', expected: null, eligible: true, correct: false });
  });

  it('counts a line from a failed extraction as produced but not found', () => {
    const result = gradeCase(GOLDEN, doc([line('3 x Office chair', { extracted: null })]));
    expect(result[1]).toMatchObject({ produced: true, found: false, fields: null });
  });
});

describe('metricsAt', () => {
  const lines = [
    graded({ eligible: true, confidence: 0.99, correct: true }), // right, READY at any threshold
    graded({ eligible: true, confidence: 0.7, correct: false }), // wrong, READY only below 0.7
    graded({ expected: { rawText: 'x', sku: null, quantity: null } }), // no match: to review
    graded({ produced: false, found: false }), // missed
    graded({ expected: null, eligible: true, confidence: 0.6 }), // freight made READY below 0.6
  ];

  it('computes the rates over all lines, with READY decided by the threshold', () => {
    expect(metricsAt(lines, 0.5)).toEqual({
      threshold: 0.5,
      lines: 5,
      autoReady: 3,
      falseAccepts: 2,
      falseAcceptRate: 0.4,
      matchPrecision: 1 / 3,
      coverage: 1 / 3,
      reviewRate: 0.2,
    });
    expect(metricsAt(lines, 0.95)).toMatchObject({ autoReady: 1, falseAccepts: 0, falseAcceptRate: 0, matchPrecision: 1, reviewRate: 0.6 });
  });

  it('reports extraction separately: found, missed, extra and field accuracy', () => {
    const withFields = [...lines, graded({ fields: { count: true, unit: false, packSize: true } })];
    expect(extractionMetrics(withFields)).toEqual({
      expectedLines: 5,
      found: 4,
      foundRate: 0.8,
      missed: 1,
      extra: 1,
      fieldsGraded: 1,
      count: 1,
      unit: 0,
      packSize: 1,
    });
  });
});

describe('the threshold sweep', () => {
  it('runs from 0.50 to 0.95 in steps of 0.05', () => {
    expect(SWEEP).toEqual([0.5, 0.55, 0.6, 0.65, 0.7, 0.75, 0.8, 0.85, 0.9, 0.95]);
  });

  const step = (threshold: number, reviewRate: number, falseAcceptRate: number): ThresholdMetrics => ({
    threshold,
    lines: 100,
    autoReady: 0,
    falseAccepts: 0,
    falseAcceptRate,
    matchPrecision: null,
    coverage: null,
    reviewRate,
  });

  it('recommends the lowest review rate with false accepts under 1%, the higher threshold on a tie', () => {
    expect(recommendThreshold([step(0.5, 0.1, 0.03), step(0.6, 0.15, 0.009), step(0.7, 0.15, 0.005), step(0.8, 0.3, 0)])).toBe(0.7);
    expect(recommendThreshold([step(0.5, 0.1, 0.01), step(0.6, 0.2, 0.02)])).toBeNull();
  });
});

describe('the CI gates', () => {
  const metrics = (falseAcceptRate: number, coverage: number): ThresholdMetrics => ({
    threshold: 0.9,
    lines: 400,
    autoReady: 200,
    falseAccepts: 0,
    falseAcceptRate,
    matchPrecision: 1,
    coverage,
    reviewRate: 0.3,
  });
  const baseline: Baseline = { model: 'm', promptVersion: 'p', threshold: 0.9, coverage: 0.8, falseAcceptRate: 0, cases: 80, date: '2026-12-10' };

  it('fail when false accepts are above 1%', () => {
    expect(checkGates(metrics(0.01, 0.8), baseline).passed).toBe(true);
    const result = checkGates(metrics(0.0125, 0.8), baseline);
    expect(result.passed).toBe(false);
    expect(result.failures[0]).toContain('false-accept rate 1.3%');
  });

  it('fail when coverage drops more than 3 points below the baseline', () => {
    expect(checkGates(metrics(0, 0.77), baseline).passed).toBe(true);
    expect(checkGates(metrics(0, 0.769), baseline)).toMatchObject({ passed: false, failures: [expect.stringContaining('coverage 76.9%')] });
  });

  it('skip the coverage gate without a baseline, or on a partial run, but still check false accepts', () => {
    expect(checkGates(metrics(0, 0.1), null)).toEqual({ passed: true, failures: [], coverageSkipped: 'no baseline.json yet' });
    expect(checkGates(metrics(0, 0.1), baseline, 'a partial run')).toMatchObject({ passed: true, coverageSkipped: 'a partial run' });
    expect(checkGates(metrics(0.05, 0.1), null).passed).toBe(false);
  });
});

describe('callCost', () => {
  it('prices tokens at the model that answered', () => {
    const usage = { inputTokens: 1_000_000, outputTokens: 100_000, cacheWriteTokens: 0, cacheReadTokens: 0 };
    expect(callCost('claude-sonnet-5-5', usage)).toBeCloseTo(2 + 1);
    expect(callCost('claude-opus-5-5', usage)).toBeCloseTo(4 + 2);
  });

  it('is unknown for a model with no price, a cache price it lacks, or no usage', () => {
    const usage = { inputTokens: 10, outputTokens: 10, cacheWriteTokens: 0, cacheReadTokens: 0 };
    expect(callCost('some-other-model', usage)).toBeNull();
    expect(callCost('claude-sonnet-5', { ...usage, cacheReadTokens: 5 })).toBeNull();
    expect(callCost('claude-sonnet-5-5', undefined)).toBeNull();
  });
});
