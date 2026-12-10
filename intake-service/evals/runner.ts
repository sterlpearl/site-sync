/**
 * Runs intake on every golden document and builds the report (SPEC 8, M8.5). The CLI is evals/run.ts;
 * this part takes its database, embedder and model as arguments, so tests can run it with a fake.
 */
import type pg from 'pg';
import type { Candidate } from '../src/catalog.ts';
import type { Embedder } from '../src/embeddings.ts';
import type { ExtractedLine } from '../src/extraction.ts';
import { processDocument } from '../src/intake.ts';
import type { LlmClient, ModelCall } from '../src/llm.ts';
import type { GoldenCase } from './golden.ts';
import {
  checkGates,
  extractionMetrics,
  gradeCase,
  isReady,
  metricsAt,
  percent,
  recommendThreshold,
  SWEEP,
  type Baseline,
  type ExtractionMetrics,
  type GateResult,
  type GradedLine,
  type ThresholdMetrics,
} from './metrics.ts';
import { callCost } from './pricing.ts';

export interface CaseResult {
  caseId: string;
  lines: GradedLine[];
  latencyMs: number;
  /** In dollars; null when any call's cost is unknown. */
  cost: number | null;
  models: string[];
  promptVersion: string;
}

/** Wraps the model so one document's calls can be counted and priced. */
class RecordingLlm implements LlmClient {
  readonly calls: ModelCall[] = [];
  private readonly inner: LlmClient;

  constructor(inner: LlmClient) {
    this.inner = inner;
  }

  get model(): string {
    return this.inner.model;
  }

  async extract(documentText: string, signal: AbortSignal): Promise<ModelCall> {
    return this.record(await this.inner.extract(documentText, signal));
  }

  async match(line: ExtractedLine, candidates: Candidate[], signal: AbortSignal): Promise<ModelCall> {
    return this.record(await this.inner.match(line, candidates, signal));
  }

  private record(call: ModelCall): ModelCall {
    this.calls.push(call);
    return call;
  }
}

export interface EvalDeps {
  pool: pg.Pool;
  embedder: Embedder;
  llm: LlmClient;
}

/**
 * Processes each case once, at threshold 0, so every line that could be READY keeps its confidence;
 * the metrics then apply each threshold to the same results, and the sweep costs one run.
 * `concurrency` documents run at a time.
 */
export async function runCases(
  deps: EvalDeps,
  cases: GoldenCase[],
  options: { concurrency?: number; onCase?: (result: CaseResult, done: number) => void } = {},
): Promise<CaseResult[]> {
  const results = new Array<CaseResult>(cases.length);
  let next = 0;
  let done = 0;
  const worker = async (): Promise<void> => {
    while (next < cases.length) {
      const index = next++;
      const golden = cases[index];
      if (golden === undefined) continue;
      const llm = new RecordingLlm(deps.llm);
      const started = performance.now();
      const processed = await processDocument({ ...deps, llm }, golden.text, 0);
      const latencyMs = performance.now() - started;
      const costs = llm.calls.map((call) => callCost(call.model, call.usage));
      const result: CaseResult = {
        caseId: golden.id,
        lines: gradeCase(golden, processed),
        latencyMs,
        cost: costs.some((c) => c === null) ? null : costs.reduce<number>((sum, c) => sum + (c ?? 0), 0),
        models: processed.models,
        promptVersion: processed.promptVersion,
      };
      results[index] = result;
      options.onCase?.(result, ++done);
    }
  };
  await Promise.all(Array.from({ length: Math.max(1, options.concurrency ?? 4) }, worker));
  return results;
}

export interface Report {
  date: string;
  /** The model asked (INTAKE_MODEL), and every model that answered (a fallback may answer some calls). */
  model: string;
  modelsAnswered: string[];
  promptVersion: string;
  cases: { total: number; generated: number; handWritten: number; partial: boolean };
  threshold: number;
  metrics: ThresholdMetrics;
  extraction: ExtractionMetrics;
  sweep: ThresholdMetrics[];
  recommendedThreshold: number | null;
  cost: { totalUsd: number | null; perDocumentUsd: number | null };
  latency: { meanMs: number; p95Ms: number };
  gates: GateResult;
  /** Every line READY at the threshold that shouldn't be, for whoever reads the report. */
  falseAccepts: { caseId: string; rawText: string; expected: string; gotSku: string | null; gotQuantity: number | null; confidence: number | null }[];
}

export function buildReport(
  results: CaseResult[],
  cases: GoldenCase[],
  options: { model: string; threshold: number; baseline: Baseline | null; partial: boolean; date?: Date },
): Report {
  const lines = results.flatMap((r) => r.lines);
  const metrics = metricsAt(lines, options.threshold);
  const sweep = SWEEP.map((t) => metricsAt(lines, t));
  const costs = results.map((r) => r.cost);
  const totalUsd = costs.some((c) => c === null) ? null : costs.reduce<number>((sum, c) => sum + (c ?? 0), 0);
  const latencies = results.map((r) => r.latencyMs).sort((a, b) => a - b);
  const promptVersions = [...new Set(results.map((r) => r.promptVersion))];
  return {
    date: (options.date ?? new Date()).toISOString(),
    model: options.model,
    modelsAnswered: [...new Set(results.flatMap((r) => r.models))].sort(),
    promptVersion: promptVersions.join(', '),
    cases: {
      total: cases.length,
      generated: cases.filter((c) => c.source === 'generated').length,
      handWritten: cases.filter((c) => c.source === 'hand-written').length,
      partial: options.partial,
    },
    threshold: options.threshold,
    metrics,
    extraction: extractionMetrics(lines),
    sweep,
    recommendedThreshold: recommendThreshold(sweep),
    cost: { totalUsd, perDocumentUsd: totalUsd === null || results.length === 0 ? null : totalUsd / results.length },
    latency: {
      meanMs: latencies.length === 0 ? 0 : latencies.reduce((a, b) => a + b, 0) / latencies.length,
      p95Ms: latencies[Math.min(latencies.length - 1, Math.ceil(latencies.length * 0.95) - 1)] ?? 0,
    },
    gates: checkGates(metrics, options.baseline, options.partial ? 'a partial run (--limit or --cases)' : null),
    falseAccepts: lines
      .filter((line) => isReady(line, options.threshold) && !line.correct)
      .map((line) => ({
        caseId: line.caseId,
        rawText: line.rawText,
        expected:
          line.expected === null
            ? 'not an item line'
            : line.expected.sku === null
              ? 'no catalog SKU'
              : `${line.expected.sku} x ${line.expected.quantity ?? '?'}`,
        gotSku: line.matchedSku,
        gotQuantity: line.quantity,
        confidence: line.confidence,
      })),
  };
}

/** The report as Markdown: what `npm run eval` prints, and what goes in a PR that changes the baseline. */
export function reportMarkdown(report: Report): string {
  const m = report.metrics;
  const e = report.extraction;
  const usd = (value: number | null, digits: number): string => (value === null ? 'unknown' : `$${value.toFixed(digits)}`);
  const out = [
    '# Intake eval report',
    '',
    `- Date: ${report.date}`,
    `- Model: ${report.model}${report.modelsAnswered.join(', ') === report.model ? '' : ` (answered: ${report.modelsAnswered.join(', ') || 'none'})`}`,
    `- Prompt version: ${report.promptVersion}`,
    `- Cases: ${report.cases.total} (${report.cases.generated} generated, ${report.cases.handWritten} hand-written)${report.cases.partial ? ', a partial run' : ''}`,
    `- Threshold: ${report.threshold}`,
    '',
    '## Metrics',
    '',
    '| Metric | Value |',
    '|---|---|',
    `| **False-accept rate** | **${percent(m.falseAcceptRate)}** (${m.falseAccepts} of ${m.lines} lines) |`,
    `| Match precision | ${percent(m.matchPrecision)} (of ${m.autoReady} READY automatically) |`,
    `| Coverage | ${percent(m.coverage)} |`,
    `| Review rate | ${percent(m.reviewRate)} |`,
    `| Lines found | ${percent(e.foundRate)} (${e.found} of ${e.expectedLines}; ${e.missed} missed, ${e.extra} extra) |`,
    `| Count accuracy | ${percent(e.count)} (of ${e.fieldsGraded}) |`,
    `| Unit accuracy | ${percent(e.unit)} |`,
    `| Pack size accuracy | ${percent(e.packSize)} |`,
    `| Cost per document | ${usd(report.cost.perDocumentUsd, 4)} (run total ${usd(report.cost.totalUsd, 2)}) |`,
    `| Latency per document | mean ${(report.latency.meanMs / 1000).toFixed(1)}s, p95 ${(report.latency.p95Ms / 1000).toFixed(1)}s |`,
    '',
    '## Threshold sweep',
    '',
    '| Threshold | Review rate | False-accept rate | Coverage |',
    '|---|---|---|---|',
    ...report.sweep.map((s) => `| ${s.threshold.toFixed(2)} | ${percent(s.reviewRate)} | ${percent(s.falseAcceptRate)} | ${percent(s.coverage)} |`),
    '',
    report.recommendedThreshold === null
      ? 'No threshold keeps false accepts under 1%.'
      : `Recommended threshold: **${report.recommendedThreshold.toFixed(2)}**, the lowest review rate with false accepts under 1%.`,
    '',
    '## Gates',
    '',
    report.gates.passed ? 'Passed.' : report.gates.failures.map((f) => `- FAILED: ${f}`).join('\n'),
  ];
  if (report.gates.coverageSkipped !== null) out.push('', `Coverage gate skipped: ${report.gates.coverageSkipped}.`);
  if (report.falseAccepts.length > 0) {
    out.push('', '## False accepts', '', '| Case | Line | Expected | Got | Confidence |', '|---|---|---|---|---|');
    for (const f of report.falseAccepts) {
      out.push(`| ${f.caseId} | ${f.rawText.replaceAll('|', '\\|')} | ${f.expected} | ${f.gotSku ?? '-'} x ${f.gotQuantity ?? '-'} | ${f.confidence ?? '-'} |`);
    }
  }
  return `${out.join('\n')}\n`;
}
