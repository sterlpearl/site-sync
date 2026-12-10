/**
 * `npm run eval` (SPEC 8, M8.5): runs the golden set through an intake service's operator API, prints
 * the metrics table, writes evals/report-<label>.md and .json, and exits 1 if a CI gate fails.
 *
 *   npm run eval                          starts this TypeScript service itself, on its own pgvector
 *                                         container; INTAKE_LLM and INTAKE_MODEL pick the model
 *   npm run eval -- --url http://127.0.0.1:3000 --label kotlin
 *                                         grades a running service instead (any implementation, SPEC 6.9),
 *                                         which must run at INTAKE_AUTO_ACCEPT_THRESHOLD=0 on a fresh
 *                                         database; --label names it (typescript when the runner starts it)
 *   npm run eval -- --limit 5             the first 5 cases, for a cheap check (no coverage gate; the
 *                                         report goes to report-<label>.partial.md)
 *   npm run eval -- --cases gen-001,gen-007
 *   npm run eval -- --update-baseline     also write evals/baseline-<label>.json (a deliberate commit)
 *
 * The gates use INTAKE_AUTO_ACCEPT_THRESHOLD (0.90 by default), the threshold the service would run
 * at in production. With INTAKE_LLM=anthropic the model is real and costs money; the SDK finds
 * ANTHROPIC_API_KEY itself; npm run eval loads ../.env if it exists.
 */
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import type { AddressInfo } from 'node:net';
import { parseArgs } from 'node:util';
import { z } from 'zod';
import { readCatalog, seedCatalog } from '../src/catalog.ts';
import { loadConfig } from '../src/config.ts';
import { createPool, migrate } from '../src/db.ts';
import { Embedder } from '../src/embeddings.ts';
import { createLlmClient } from '../src/llm.ts';
import { buildOperatorApp } from '../src/server.ts';
import { readGolden } from './golden.ts';
import { percent, type Baseline } from './metrics.ts';
import { buildReport, reportMarkdown, runCases } from './runner.ts';


const BaselineFile = z.object({
  model: z.string(),
  promptVersion: z.string(),
  threshold: z.number(),
  coverage: z.number(),
  falseAcceptRate: z.number(),
  cases: z.number().int(),
  date: z.string(),
});

const { values: args } = parseArgs({
  options: {
    url: { type: 'string' },
    limit: { type: 'string' },
    cases: { type: 'string' },
    'update-baseline': { type: 'boolean', default: false },
    concurrency: { type: 'string', default: '4' },
    label: { type: 'string' },
  },
});

// Each implementation has its own baseline and report (SPEC 6.9).
if (args.url !== undefined && args.label === undefined) throw new Error('--url needs --label, the implementation it grades (typescript, kotlin)');
const label = z.string().regex(/^[a-z][a-z0-9-]*$/, 'a label is lower case: typescript, kotlin').parse(args.label ?? 'typescript');
const BASELINE_FILE = new URL(`./baseline-${label}.json`, import.meta.url);

let cases = await readGolden();
if (args.cases !== undefined) {
  const wanted = new Set(args.cases.split(',').map((id) => id.trim()));
  cases = cases.filter((c) => wanted.has(c.id));
  if (cases.length !== wanted.size) throw new Error(`unknown case in --cases ${args.cases}`);
}
if (args.limit !== undefined) cases = cases.slice(0, z.coerce.number().int().positive().parse(args.limit));
const partial = args.cases !== undefined || args.limit !== undefined;
if (args['update-baseline'] && partial) throw new Error('--update-baseline needs a full run: drop --limit and --cases');
// A partial run writes beside the committed report, never over it.
const reportName = `report-${label}${partial ? '.partial' : ''}`;
const REPORT_MD = new URL(`./${reportName}.md`, import.meta.url);
const REPORT_JSON = new URL(`./${reportName}.json`, import.meta.url);

// The threshold the gates judge: the one production would use. Same parsing as the service's config.
const gateThreshold = z
  .preprocess((v) => (v === '' ? undefined : v), z.coerce.number().min(0).max(1).default(0.9))
  .parse(process.env['INTAKE_AUTO_ACCEPT_THRESHOLD']);

const service = args.url === undefined ? await startService() : { url: args.url, model: null, stop: async () => {} };
try {
  const baseline = existsSync(BASELINE_FILE) ? BaselineFile.parse(JSON.parse(readFileSync(BASELINE_FILE, 'utf8'))) : null;
  console.error(`Running ${cases.length} cases against ${service.url}...`);
  const results = await runCases(service.url, cases, {
    concurrency: z.coerce.number().int().positive().parse(args.concurrency),
    onCase: (_result, done) => {
      if (done % 10 === 0 || done === cases.length) console.error(`  ${done}/${cases.length}`);
    },
  });

  const answered = [...new Set(results.flatMap((r) => r.models))].sort();
  const report = buildReport(results, cases, {
    label,
    model: service.model ?? answered.join(', '),
    threshold: gateThreshold,
    baseline,
    partial,
  });
  const markdown = reportMarkdown(report);
  writeFileSync(REPORT_MD, markdown);
  writeFileSync(REPORT_JSON, `${JSON.stringify(report, null, 2)}\n`);
  console.log(markdown);

  if (args['update-baseline']) {
    const next: Baseline = {
      model: report.model,
      promptVersion: report.promptVersion,
      threshold: report.threshold,
      coverage: report.metrics.coverage ?? 0,
      falseAcceptRate: report.metrics.falseAcceptRate,
      cases: report.cases.total,
      date: report.date,
    };
    writeFileSync(BASELINE_FILE, `${JSON.stringify(next, null, 2)}\n`);
    console.error(`Wrote evals/baseline-${label}.json: coverage ${percent(next.coverage)} at threshold ${next.threshold}.`);
  }
  if (!report.gates.passed) process.exitCode = 1;
} finally {
  await service.stop();
}

/**
 * This TypeScript service, in this process, at threshold 0, on its own database: DATABASE_URL if
 * set (it must be fresh), else a new pgvector container.
 */
async function startService(): Promise<{ url: string; model: string; stop: () => Promise<void> }> {
  process.env['LOG_LEVEL'] ??= 'warn';
  let stopContainer = async (): Promise<void> => {};
  let databaseUrl = process.env['DATABASE_URL'];
  if (databaseUrl === undefined || databaseUrl === '') {
    const { PostgreSqlContainer } = await import('@testcontainers/postgresql');
    const container = await new PostgreSqlContainer('pgvector/pgvector:pg16').start();
    databaseUrl = container.getConnectionUri();
    stopContainer = async () => void (await container.stop());
  }
  const config = loadConfig({ ...process.env, DATABASE_URL: databaseUrl });
  const vector = await migrate(databaseUrl);
  const pool = createPool(databaseUrl, vector);
  const [embedder, llm, catalog] = await Promise.all([Embedder.load(), createLlmClient(config), readCatalog()]);
  await seedCatalog(pool, embedder, catalog);
  const app = buildOperatorApp({ pool, embedder, llm, sites: config.INTAKE_SITES, threshold: 0 });
  await app.listen({ host: '127.0.0.1', port: 0 });
  const { port } = app.server.address() as AddressInfo;
  return {
    url: `http://127.0.0.1:${port}`,
    model: llm.model,
    stop: async () => {
      await app.close();
      await Promise.allSettled([pool.end(), embedder.dispose()]);
      await stopContainer();
    },
  };
}
