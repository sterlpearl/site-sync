/**
 * Grading and metrics for the eval suite (SPEC 8, M8.5). Pure functions: the runner feeds them what
 * intake produced for each golden document, and they say how good it was.
 */
import type { ExtractedLine } from '../src/extraction.ts';
import { normalizeUnit, parseCount, parsePackSize } from '../src/quantity.ts';
import type { ExpectedLine, GoldenCase } from './golden.ts';

/** What grading needs from each line intake returned: the parts of the operator API's line (SPEC 6.8). */
export interface IntakeLine {
  rawText: string;
  extracted: ExtractedLine | null;
  matchedSku: string | null;
  confidence: number | null;
  quantity: number | null;
  /** As decided at threshold 0 (the eval's service runs there), so AUTO means READY at any threshold its confidence meets. */
  decision: string;
}

/** One line of "all lines" (SPEC 8): an expected line, or an extra line intake produced. */
export interface GradedLine {
  caseId: string;
  rawText: string;
  /** Null for an extra line: one intake produced that isn't an expected line. */
  expected: ExpectedLine | null;
  /** Intake produced this line (expected lines it missed are false). */
  produced: boolean;
  /** The model read it: extraction worked for its document. */
  found: boolean;
  /** Per field, whether extraction got it right; null when the line wasn't found or has no expected fields. */
  fields: { count: boolean; unit: boolean; packSize: boolean } | null;
  /** READY at some threshold: matched, with a clean quantity. Whether it is READY depends on its confidence. */
  eligible: boolean;
  confidence: number | null;
  matchedSku: string | null;
  quantity: number | null;
  /** READY would be right: the expected SKU and quantity. */
  correct: boolean;
}

/** Lines compare by their text with case and runs of whitespace ignored. */
export function normalizeText(text: string): string {
  return text.trim().replace(/\s+/g, ' ').toLowerCase();
}

/**
 * Pairs what intake produced with the expected lines: first by the same text, then by one text
 * containing the other (the model may drop a price or a code). Each line pairs at most once.
 */
export function gradeCase(golden: GoldenCase, lines: IntakeLine[]): GradedLine[] {
  const remaining = new Set(lines);
  const pairs = new Map<ExpectedLine, IntakeLine>();
  const take = (test: (expected: string, got: string) => boolean): void => {
    for (const expected of golden.expected) {
      if (pairs.has(expected)) continue;
      const want = normalizeText(expected.rawText);
      const found = [...remaining].find((line) => test(want, normalizeText(line.rawText)));
      if (found === undefined) continue;
      pairs.set(expected, found);
      remaining.delete(found);
    }
  };
  take((want, got) => want === got);
  take((want, got) => got.length > 0 && (want.includes(got) || got.includes(want)));

  const graded = golden.expected.map((expected) => grade(golden.id, expected.rawText, expected, pairs.get(expected) ?? null));
  for (const extra of remaining) graded.push(grade(golden.id, extra.rawText, null, extra));
  return graded;
}

function grade(caseId: string, rawText: string, expected: ExpectedLine | null, line: IntakeLine | null): GradedLine {
  const eligible = line?.decision === 'AUTO';
  const found = line !== null && line.extracted !== null;
  return {
    caseId,
    rawText,
    expected,
    produced: line !== null,
    found,
    fields: found && expected?.fields !== undefined && line.extracted !== null ? gradeFields(expected.fields, line.extracted) : null,
    eligible,
    confidence: line?.confidence ?? null,
    matchedSku: line?.matchedSku ?? null,
    quantity: line?.quantity ?? null,
    correct:
      eligible && expected !== null && expected.sku !== null && line.matchedSku === expected.sku && line.quantity === expected.quantity,
  };
}

/** The model copies fields as written; these compare them in the canonical form the golden set uses. */
function gradeFields(
  want: NonNullable<ExpectedLine['fields']>,
  got: { count: string; unit: string; packSize: string | null },
): { count: boolean; unit: boolean; packSize: boolean } {
  return {
    count: parseCount(got.count) === want.count,
    unit: normalizeUnit(got.unit) === want.unit,
    packSize: want.packSize === null ? got.packSize === null : got.packSize !== null && parsePackSize(got.packSize) === want.packSize,
  };
}

/** The decision metrics at one threshold (SPEC 8). Rates are shares from 0 to 1; null when there's nothing to divide by. */
export interface ThresholdMetrics {
  threshold: number;
  lines: number;
  autoReady: number;
  falseAccepts: number;
  /** Automatically READY lines with the wrong SKU or quantity, as a share of all lines. The headline number. */
  falseAcceptRate: number;
  /** Of the automatically READY lines, the share that are right. */
  matchPrecision: number | null;
  /** The share of matchable lines made READY automatically, and right. */
  coverage: number | null;
  /** The share of all lines sent to a person. */
  reviewRate: number;
}

export function isReady(line: GradedLine, threshold: number): boolean {
  return line.eligible && line.confidence !== null && line.confidence >= threshold;
}

export function metricsAt(lines: GradedLine[], threshold: number): ThresholdMetrics {
  const ready = lines.filter((line) => isReady(line, threshold));
  const right = ready.filter((line) => line.correct);
  const matchable = lines.filter((line) => line.expected !== null && line.expected.sku !== null);
  const review = lines.filter((line) => line.produced && !isReady(line, threshold));
  return {
    threshold,
    lines: lines.length,
    autoReady: ready.length,
    falseAccepts: ready.length - right.length,
    falseAcceptRate: share(ready.length - right.length, lines.length) ?? 0,
    matchPrecision: share(right.length, ready.length),
    coverage: share(matchable.filter((line) => right.includes(line)).length, matchable.length),
    reviewRate: share(review.length, lines.length) ?? 0,
  };
}

export interface ExtractionMetrics {
  expectedLines: number;
  found: number;
  /** The share of expected lines the model read. */
  foundRate: number | null;
  /** Expected lines intake didn't produce at all: neither READY nor sent to a person. */
  missed: number;
  /** Extra lines: produced, but not expected (freight read as an item, or a header after a failed extraction). */
  extra: number;
  /** Field accuracy over the found lines that have expected fields. */
  fieldsGraded: number;
  count: number | null;
  unit: number | null;
  packSize: number | null;
}

export function extractionMetrics(lines: GradedLine[]): ExtractionMetrics {
  const expected = lines.filter((line) => line.expected !== null);
  const found = expected.filter((line) => line.found);
  const graded = found.flatMap((line) => (line.fields === null ? [] : [line.fields]));
  return {
    expectedLines: expected.length,
    found: found.length,
    foundRate: share(found.length, expected.length),
    missed: expected.filter((line) => !line.produced).length,
    extra: lines.filter((line) => line.expected === null).length,
    fieldsGraded: graded.length,
    count: share(graded.filter((f) => f.count).length, graded.length),
    unit: share(graded.filter((f) => f.unit).length, graded.length),
    packSize: share(graded.filter((f) => f.packSize).length, graded.length),
  };
}

/** 0.50, 0.55, ... 0.95 (SPEC 8). */
export const SWEEP = Array.from({ length: 10 }, (_, i) => Math.round((0.5 + i * 0.05) * 100) / 100);

/** The most false accepts allowed, as a share of all lines (SPEC 8, 9.16). */
export const MAX_FALSE_ACCEPT_RATE = 0.01;

/** How far coverage may fall below the baseline, in points, before CI fails. */
export const MAX_COVERAGE_DROP = 0.03;

/**
 * The threshold the sweep recommends: the lowest review rate that keeps false accepts under 1%.
 * On a tie, the higher threshold, since it's the safer one. Null if no threshold qualifies.
 */
export function recommendThreshold(sweep: ThresholdMetrics[]): number | null {
  let best: ThresholdMetrics | null = null;
  for (const step of sweep) {
    if (step.falseAcceptRate >= MAX_FALSE_ACCEPT_RATE) continue;
    if (best === null || step.reviewRate < best.reviewRate || (step.reviewRate === best.reviewRate && step.threshold > best.threshold)) best = step;
  }
  return best?.threshold ?? null;
}

export interface Baseline {
  model: string;
  promptVersion: string;
  threshold: number;
  coverage: number;
  falseAcceptRate: number;
  cases: number;
  date: string;
}

export interface GateResult {
  passed: boolean;
  failures: string[];
  /** Why the coverage gate didn't run, if it didn't. */
  coverageSkipped: string | null;
}

/** CI's gates (SPEC 8): false accepts above 1%, or coverage more than 3 points below the baseline. */
export function checkGates(metrics: ThresholdMetrics, baseline: Baseline | null, coverageSkipped: string | null = null): GateResult {
  const failures: string[] = [];
  if (metrics.falseAcceptRate > MAX_FALSE_ACCEPT_RATE) {
    failures.push(`false-accept rate ${percent(metrics.falseAcceptRate)} is above ${percent(MAX_FALSE_ACCEPT_RATE)}`);
  }
  let skipped = coverageSkipped;
  if (skipped === null && baseline === null) skipped = 'no baseline for this implementation yet';
  if (skipped === null && baseline !== null) {
    const coverage = metrics.coverage ?? 0;
    // A small tolerance, so a drop of exactly 3 points isn't failed by floating-point error.
    if (coverage < baseline.coverage - MAX_COVERAGE_DROP - 1e-9) {
      failures.push(`coverage ${percent(coverage)} is more than 3 points below the baseline's ${percent(baseline.coverage)}`);
    }
  }
  return { passed: failures.length === 0, failures, coverageSkipped: skipped };
}

export function share(part: number, whole: number): number | null {
  return whole === 0 ? null : part / whole;
}

export function percent(value: number | null): string {
  return value === null ? 'n/a' : `${(value * 100).toFixed(1)}%`;
}
