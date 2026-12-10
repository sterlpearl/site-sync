import Fastify, { type FastifyInstance, type FastifyReply } from 'fastify';
import type pg from 'pg';
import { z } from 'zod';
import type { Embedder } from './embeddings.ts';
import { ModelBudget, MODEL_BUDGET_MS } from './extraction.ts';
import { processDocument } from './intake.ts';
import { UsageRecorder, type LlmClient } from './llm.ts';
import {
  ackReceipt, decideLine, documentIdOf, findDocument, MAX_RECEIPTS, readyReceipts, ReviewAction, reviewQueue, saveDocument,
} from './store.ts';

export interface OperatorDeps {
  pool: pg.Pool;
  embedder: Embedder;
  llm: LlmClient;
  sites: string[];
  threshold: number;
  /** The model budget per document (SPEC 6.8: 60s); tests shorten it. */
  modelBudgetMs?: number;
}

export interface SiteDeps {
  pool: pg.Pool;
}

/** A document's text. 1 MB is far beyond any packing slip; it only stops runaway requests. */
const DocumentBody = z.object({ text: z.string().trim().min(1).max(1_000_000) }).strict();
const DocumentParams = z.object({ siteId: z.string() });
const ReviewParams = z.object({ documentId: z.string(), lineNo: z.coerce.number().int().positive() });
const ReviewQuery = z.object({ siteId: z.string().min(1).optional() });
const SiteParams = z.object({ siteId: z.string() });
/** The last segment of POST .../receipts/{receiptId}:ack. */
const AckParams = SiteParams.extend({ receiptAction: z.string().regex(/:ack$/).transform((s) => s.slice(0, -':ack'.length)).pipe(z.uuid()) });
const ReceiptsQuery = z.object({ limit: z.coerce.number().int().positive().default(MAX_RECEIPTS) });

function newApp(): FastifyInstance {
  const app = Fastify({ logger: { level: process.env.LOG_LEVEL ?? 'info' } });
  app.get('/health', async () => ({ status: 'UP' }));
  return app;
}

function badRequest(reply: FastifyReply, error: z.ZodError | string): FastifyReply {
  return reply.code(400).send({ error: typeof error === 'string' ? error : z.prettifyError(error) });
}

function notFound(reply: FastifyReply, what: string): FastifyReply {
  return reply.code(404).send({ error: `${what} not found` });
}

/** The operator API (SPEC 6.8, port 3000): submit documents and review lines. No auth; compose publishes it on 127.0.0.1 only. */
export function buildOperatorApp(deps: OperatorDeps): FastifyInstance {
  const app = newApp();

  app.post('/v1/sites/:siteId/documents', async (request, reply) => {
    const { siteId } = DocumentParams.parse(request.params);
    if (!deps.sites.includes(siteId)) return notFound(reply, `site ${siteId}`);
    const body = DocumentBody.safeParse(request.body);
    if (!body.success) return badRequest(reply, body.error);

    // The same document for the same site returns the first result and creates nothing (SPEC 6.8).
    const documentId = documentIdOf(siteId, body.data.text);
    const existing = await findDocument(deps.pool, documentId);
    if (existing !== null) return reply.code(200).send(existing);

    const budget = new ModelBudget(deps.modelBudgetMs ?? MODEL_BUDGET_MS);
    const llm = new UsageRecorder(deps.llm);
    const processed = await processDocument({ ...deps, llm }, body.data.text, deps.threshold, budget);
    const model = processed.models.length > 0 ? processed.models.join(', ') : deps.llm.model;
    const stored = await saveDocument(
      deps.pool,
      { documentId, siteId, text: body.data.text, model, threshold: deps.threshold, usage: llm.usage() },
      processed,
    );
    return reply.code(201).send(stored);
  });

  app.get('/v1/documents/:documentId', async (request, reply) => {
    const { documentId } = z.object({ documentId: z.string() }).parse(request.params);
    const doc = await findDocument(deps.pool, documentId);
    return doc === null ? notFound(reply, `document ${documentId}`) : reply.send(doc);
  });

  app.get('/v1/review', async (request, reply) => {
    const query = ReviewQuery.safeParse(request.query);
    if (!query.success) return badRequest(reply, query.error);
    if (query.data.siteId !== undefined && !deps.sites.includes(query.data.siteId)) return notFound(reply, `site ${query.data.siteId}`);
    return reply.send({ lines: await reviewQueue(deps.pool, query.data.siteId) });
  });

  app.post('/v1/review/:documentId/:lineNo', async (request, reply) => {
    const params = ReviewParams.safeParse(request.params);
    if (!params.success) return notFound(reply, 'line');
    const action = ReviewAction.safeParse(request.body);
    if (!action.success) return badRequest(reply, action.error);
    const result = await decideLine(deps.pool, params.data.documentId, params.data.lineNo, action.data);
    switch (result.status) {
      case 'decided':
        return reply.send(result.line);
      case 'not-found':
        return notFound(reply, `line ${params.data.documentId}/${params.data.lineNo}`);
      case 'conflict':
        return reply.code(409).send({ error: `the line was already decided: ${result.decision}` });
      case 'invalid':
        return badRequest(reply, result.message);
    }
  });

  return app;
}

/**
 * The site API (SPEC 6.8, port 3001). Only ingest-api can reach it, and it sets `X-Site-Id` to the
 * site it authenticated (9.15), so a request for any other site is refused.
 */
export function buildSiteApp(deps: SiteDeps): FastifyInstance {
  const app = newApp();

  app.addHook('preHandler', async (request, reply) => {
    if (!request.url.startsWith('/internal/')) return;
    const { siteId } = SiteParams.parse(request.params);
    if (request.headers['x-site-id'] !== siteId) return reply.code(403).send({ error: `not authorized for site ${siteId}` });
  });

  app.get('/internal/sites/:siteId/receipts', async (request, reply) => {
    const { siteId } = SiteParams.parse(request.params);
    const query = ReceiptsQuery.safeParse(request.query);
    if (!query.success) return badRequest(reply, query.error);
    return reply.send({ receipts: await readyReceipts(deps.pool, siteId, query.data.limit) });
  });

  // Fastify can't put a literal ':ack' right after a parameter, so the segment is split here.
  app.post('/internal/sites/:siteId/receipts/:receiptAction', async (request, reply) => {
    const params = AckParams.safeParse(request.params);
    if (!params.success) return notFound(reply, 'receipt');
    const receiptId = params.data.receiptAction;
    const acked = await ackReceipt(deps.pool, params.data.siteId, receiptId);
    return acked === 'acked' ? reply.code(204).send() : notFound(reply, `receipt ${receiptId}`);
  });

  return app;
}
