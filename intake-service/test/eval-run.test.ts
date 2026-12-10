import type { AddressInfo } from 'node:net';
import { PostgreSqlContainer, type StartedPostgreSqlContainer } from '@testcontainers/postgresql';
import type pg from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { readGolden, type GoldenCase } from '../evals/golden.ts';
import { buildReport, EvalTargetError, reportMarkdown, runCases } from '../evals/runner.ts';
import { readCatalog, seedCatalog, type Candidate } from '../src/catalog.ts';
import { createPool, migrate } from '../src/db.ts';
import { Embedder } from '../src/embeddings.ts';
import type { ExtractedLine } from '../src/extraction.ts';
import type { LlmClient, ModelCall } from '../src/llm.ts';
import { buildOperatorApp } from '../src/server.ts';

/**
 * A stand-in model that reads the golden set's own answers: every line found, every field right, and
 * the expected SKU picked when it's among the candidates. `overconfident` picks the nearest candidate
 * instead, sure of itself, which is what a broken prompt looks like to the gates.
 */
class GoldenModel implements LlmClient {
  readonly model = 'golden';
  private readonly cases: GoldenCase[];
  private readonly overconfident: boolean;

  constructor(cases: GoldenCase[], overconfident = false) {
    this.cases = cases;
    this.overconfident = overconfident;
  }

  async extract(documentText: string): Promise<ModelCall> {
    const golden = this.cases.find((c) => c.text === documentText);
    const lines = (golden?.expected ?? []).map((line) => ({
      rawText: line.rawText,
      description: line.rawText,
      count: String(line.fields?.count ?? 1),
      unit: line.fields?.unit ?? 'each',
      packSize: line.fields?.packSize == null ? null : String(line.fields.packSize),
    }));
    return { output: { lines }, model: this.model };
  }

  async match(line: ExtractedLine, candidates: Candidate[]): Promise<ModelCall> {
    if (this.overconfident) return { output: { sku: candidates[0]?.sku ?? null, confidence: 0.99 }, model: this.model };
    const expected = this.cases.flatMap((c) => c.expected).find((e) => e.rawText === line.rawText);
    const sku = expected?.sku != null && candidates.some((c) => c.sku === expected.sku) ? expected.sku : null;
    return { output: { sku, confidence: sku === null ? 0.5 : 0.99 }, model: this.model };
  }
}

describe('the eval runner', () => {
  let container: StartedPostgreSqlContainer;
  let pool: pg.Pool;
  let embedder: Embedder;
  let cases: GoldenCase[];

  beforeAll(async () => {
    let catalog;
    [container, embedder, catalog, cases] = await Promise.all([
      new PostgreSqlContainer('pgvector/pgvector:pg16').start(),
      Embedder.load(),
      readCatalog(),
      readGolden().then((all) => all.slice(0, 8)),
    ]);
    await migrate(container.getConnectionUri());
    pool = createPool(container.getConnectionUri());
    await seedCatalog(pool, embedder, catalog);
  });

  /** The operator API over HTTP, with a clean database, as the eval sees a service. */
  async function serve(llm: LlmClient, threshold = 0): Promise<{ url: string; close: () => Promise<void> }> {
    await pool.query('TRUNCATE line, document');
    const app = buildOperatorApp({ pool, embedder, llm, sites: ['site-a', 'site-b'], threshold });
    await app.listen({ host: '127.0.0.1', port: 0 });
    return { url: `http://127.0.0.1:${(app.server.address() as AddressInfo).port}`, close: () => app.close() };
  }

  afterAll(async () => {
    await pool?.end();
    await embedder?.dispose();
    await container?.stop();
  });

  it('grades a model that gets everything right: no false accepts, every field right, and the gates pass', async () => {
    const service = await serve(new GoldenModel(cases));
    const results = await runCases(service.url, cases, { concurrency: 2 }).finally(service.close);
    const report = buildReport(results, cases, { label: 'test', model: 'golden', threshold: 0.95, baseline: null, partial: false });

    expect(report.metrics.falseAcceptRate).toBe(0);
    expect(report.metrics.matchPrecision).toBe(1);
    expect(report.extraction).toMatchObject({ foundRate: 1, missed: 0, extra: 0, count: 1, unit: 1, packSize: 1 });
    expect(report.metrics.coverage).toBeGreaterThan(0);
    expect(report.gates).toEqual({ passed: true, failures: [], coverageSkipped: 'no baseline for this implementation yet' });
    // The fake reports no token usage, so cost is unknown rather than zero.
    expect(report.cost.totalUsd).toBeNull();

    const markdown = reportMarkdown(report);
    expect(markdown).toContain('| **False-accept rate** | **0.0%**');
    expect(markdown).toContain('| 0.50 |');
    expect(markdown).toContain('Coverage gate skipped: no baseline for this implementation yet.');
  });

  it('fails the gates for an overconfident model, and lists its false accepts', async () => {
    const service = await serve(new GoldenModel(cases, true));
    const results = await runCases(service.url, cases).finally(service.close);
    const report = buildReport(results, cases, { label: 'test', model: 'golden', threshold: 0.95, baseline: null, partial: false });

    expect(report.metrics.falseAcceptRate).toBeGreaterThan(0.01);
    expect(report.gates.passed).toBe(false);
    expect(report.falseAccepts.length).toBe(report.metrics.falseAccepts);
    expect(report.falseAccepts.some((f) => f.expected === 'no catalog SKU')).toBe(true);
    expect(reportMarkdown(report)).toContain('- FAILED: false-accept rate');
  });

  it('refuses a service that decides at another threshold, since the sweep needs every eligible line', async () => {
    const service = await serve(new GoldenModel(cases), 0.95);
    await expect(runCases(service.url, cases.slice(0, 1)).finally(service.close)).rejects.toThrow(/INTAKE_AUTO_ACCEPT_THRESHOLD=0/);
  });

  it("refuses a document the service had already processed: its usage and latency are not from this run", async () => {
    const service = await serve(new GoldenModel(cases));
    try {
      await runCases(service.url, cases.slice(0, 1));
      await expect(runCases(service.url, cases.slice(0, 1))).rejects.toBeInstanceOf(EvalTargetError);
    } finally {
      await service.close();
    }
  });
});
