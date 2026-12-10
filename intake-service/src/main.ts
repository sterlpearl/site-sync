import { loadConfig } from './config.ts';
import { createPool, migrate } from './db.ts';
import { Embedder } from './embeddings.ts';
import { createLlmClient } from './llm.ts';
import { buildOperatorApp, buildSiteApp } from './server.ts';

const config = loadConfig();
const vector = await migrate(config.DATABASE_URL);
const pool = createPool(config.DATABASE_URL, vector);
const [embedder, llm] = await Promise.all([Embedder.load(), createLlmClient(config)]);

const operator = buildOperatorApp({ pool, embedder, llm, sites: config.INTAKE_SITES, threshold: config.INTAKE_AUTO_ACCEPT_THRESHOLD });
const site = buildSiteApp({ pool });
// In a container both listen on every interface; compose publishes only 3000, and only on
// 127.0.0.1, and leaves 3001 to ingest-api on the compose network (SPEC 6.8, 7).
await operator.listen({ host: '0.0.0.0', port: config.INTAKE_OPERATOR_PORT });
await site.listen({ host: '0.0.0.0', port: config.INTAKE_SITE_PORT });

async function shutdown(): Promise<void> {
  await Promise.allSettled([operator.close(), site.close()]);
  await Promise.allSettled([pool.end(), embedder.dispose()]);
  process.exit(0);
}
process.once('SIGTERM', () => void shutdown());
process.once('SIGINT', () => void shutdown());
