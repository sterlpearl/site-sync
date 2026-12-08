import { loadConfig } from './config.ts';
import { createPool, migrate } from './db.ts';
import { buildOperatorApp, buildSiteApp } from './server.ts';

const config = loadConfig();
await migrate(config.DATABASE_URL);
const pool = createPool(config.DATABASE_URL);

const operator = buildOperatorApp();
const site = buildSiteApp();
// In a container both listen on every interface; compose publishes only 3000, and only on
// 127.0.0.1, and leaves 3001 to ingest-api on the compose network (SPEC 6.8, 7).
await operator.listen({ host: '0.0.0.0', port: config.INTAKE_OPERATOR_PORT });
await site.listen({ host: '0.0.0.0', port: config.INTAKE_SITE_PORT });

async function shutdown(): Promise<void> {
  await Promise.allSettled([operator.close(), site.close()]);
  await pool.end();
  process.exit(0);
}
process.once('SIGTERM', () => void shutdown());
process.once('SIGINT', () => void shutdown());
