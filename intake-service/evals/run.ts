/**
 * `npm run eval` (SPEC 8, M8.5): runs intake on the golden set with the configured model, prints the
 * metrics table, writes evals/report.md and evals/report.json, and exits 1 if a CI gate fails.
 *
 *   npm run eval                          every case; INTAKE_LLM and INTAKE_MODEL pick the model
 *   npm run eval -- --limit 5             the first 5 cases, for a cheap check (no coverage gate)
 *   npm run eval -- --cases gen-001,gen-007
 *   npm run eval -- --update-baseline     also write evals/baseline.json (a deliberate commit)
 *
 * It uses DATABASE_URL if set, else starts its own pgvector container. With INTAKE_LLM=anthropic it
 * calls the real model and costs money; the SDK finds ANTHROPIC_API_KEY (from .env) itself.
 */
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { parseArgs } from 'node:util';
import { z } from 'zod';
import { readCatalog, seedCatalog } from '../src/catalog.ts';
import { loadConfig } from '../src/config.ts';
import { createPool, migrate } from '../src/db.ts';
import { Embedder } from '../src/embeddings.ts';
import { createLlmClient } from '../src/llm.ts';
import { readGolden } from './golden.ts';
import { percent, type Baseline } from './metrics.ts';
import { buildReport, reportMarkdown, runCases } from './runner.ts';

const BASELINE_FILE = new URL('./baseline.json', import.meta.url);
const REPORT_MD = new URL('./report.md', import.meta.url);
const REPORT_JSON = new URL('./report.json', import.meta.url);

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
    limit: { type: 'string' },
    cases: { type: 'string' },
    'update-baseline': { type: 'boolean', default: false },
    concurrency: { type: 'string', default: '4' },
  },
});

let cases = await readGolden();
if (args.cases !== undefined) {
  const wanted = new Set(args.cases.split(',').map((id) => id.trim()));
  cases = cases.filter((c) => wanted.has(c.id));
  if (cases.length !== wanted.size) throw new Error(`unknown case in --cases ${args.cases}`);
}
if (args.limit !== undefined) cases = cases.slice(0, z.coerce.number().int().positive().parse(args.limit));
const partial = args.cases !== undefined || args.limit !== undefined;
if (args['update-baseline'] && partial) throw new Error('--update-baseline needs a full run: drop --limit and --cases');

// Its own database unless DATABASE_URL names one: the eval seeds the catalog, so a disposable one is best.
let stopContainer = async (): Promise<void> => {};
let databaseUrl = process.env['DATABASE_URL'];
if (databaseUrl === undefined || databaseUrl === '') {
  const { PostgreSqlContainer } = await import('@testcontainers/postgresql');
  const container = await new PostgreSqlContainer('pgvector/pgvector:pg16').start();
  databaseUrl = container.getConnectionUri();
  stopContainer = async () => void (await container.stop());
}
const config = loadConfig({ ...process.env, DATABASE_URL: databaseUrl });
await migrate(databaseUrl);
const pool = createPool(databaseUrl);
const [embedder, llm, catalog] = await Promise.all([Embedder.load(), createLlmClient(config), readCatalog()]);

try {
  await seedCatalog(pool, embedder, catalog);
  const baseline = existsSync(BASELINE_FILE) ? BaselineFile.parse(JSON.parse(readFileSync(BASELINE_FILE, 'utf8'))) : null;

  console.error(`Running ${cases.length} cases with ${config.INTAKE_LLM === 'fake' ? 'the fake model' : config.INTAKE_MODEL}...`);
  const results = await runCases({ pool, embedder, llm }, cases, {
    concurrency: z.coerce.number().int().positive().parse(args.concurrency),
    onCase: (_result, done) => {
      if (done % 10 === 0 || done === cases.length) console.error(`  ${done}/${cases.length}`);
    },
  });

  const report = buildReport(results, cases, {
    model: llm.model,
    threshold: config.INTAKE_AUTO_ACCEPT_THRESHOLD,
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
    console.error(`Wrote evals/baseline.json: coverage ${percent(next.coverage)} at threshold ${next.threshold}.`);
  }
  if (!report.gates.passed) process.exitCode = 1;
} finally {
  await Promise.allSettled([pool.end(), embedder.dispose()]);
  await stopContainer();
}
