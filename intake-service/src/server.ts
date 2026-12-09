import Fastify, { type FastifyInstance } from 'fastify';

/** The operator API (SPEC 6.8, port 3000). Documents and review come in later M8 steps. */
export function buildOperatorApp(): FastifyInstance {
  const app = Fastify({ logger: { level: process.env.LOG_LEVEL ?? 'info' } });
  app.get('/health', async () => ({ status: 'UP' }));
  return app;
}

/** The site API (SPEC 6.8, port 3001), which only ingest-api calls. Receipts come in M8.4. */
export function buildSiteApp(): FastifyInstance {
  const app = Fastify({ logger: { level: process.env.LOG_LEVEL ?? 'info' } });
  app.get('/health', async () => ({ status: 'UP' }));
  return app;
}
