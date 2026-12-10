import { PostgreSqlContainer, type StartedPostgreSqlContainer } from '@testcontainers/postgresql';
import type { FastifyInstance } from 'fastify';
import type pg from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { readCatalog, seedCatalog } from '../src/catalog.ts';
import { createPool, migrate } from '../src/db.ts';
import { Embedder } from '../src/embeddings.ts';
import { FakeLlmClient } from '../src/fake-llm.ts';
import { buildOperatorApp, buildSiteApp } from '../src/server.ts';
import { documentIdOf, receiptIdOf, type DocumentView, type LineView } from '../src/store.ts';

const DOCUMENT = `PACKING SLIP PS-API-1
Ship to: Site A

4 box Nitrile gloves, powder-free, medium
6 roll Packing tape, clear, 48 mm x 100 m
1 Office chair, ergonomic, mesh back`;

const LINES = [
  { rawText: '4 box Nitrile gloves, powder-free, medium', description: 'Nitrile gloves, powder-free, medium', count: '4', unit: 'box', packSize: null },
  { rawText: '6 roll Packing tape, clear, 48 mm x 100 m', description: 'Packing tape, clear, 48 mm x 100 m', count: '6', unit: 'roll', packSize: null },
  { rawText: '1 Office chair, ergonomic, mesh back', description: 'Office chair, ergonomic, mesh back', count: '1', unit: 'each', packSize: null },
];

const llm = new FakeLlmClient([
  {
    documentContains: 'PS-API-1',
    extract: [{ output: { lines: LINES } }],
    match: [
      { description: LINES[0]!.description, answers: [{ output: { sku: 'SKU-75', confidence: 0.98 } }] },
      { description: LINES[1]!.description, answers: [{ output: { sku: 'SKU-84', confidence: 0.6 } }] },
      { description: LINES[2]!.description, answers: [{ output: { sku: null, confidence: 0.9 } }] },
    ],
  },
]);

describe('intake APIs', () => {
  let container: StartedPostgreSqlContainer;
  let pool: pg.Pool;
  let embedder: Embedder;
  let operator: FastifyInstance;
  let site: FastifyInstance;

  beforeAll(async () => {
    let catalog;
    [container, embedder, catalog] = await Promise.all([
      new PostgreSqlContainer('pgvector/pgvector:pg16').start(),
      Embedder.load(),
      readCatalog(),
    ]);
    await migrate(container.getConnectionUri());
    pool = createPool(container.getConnectionUri());
    await seedCatalog(pool, embedder, catalog);
    operator = buildOperatorApp({ pool, embedder, llm, sites: ['site-a', 'site-b'], threshold: 0.9 });
    site = buildSiteApp({ pool });
  });

  afterAll(async () => {
    await operator?.close();
    await site?.close();
    await pool?.end();
    await embedder?.dispose();
    await container?.stop();
  });

  async function submit(siteId: string, text: string) {
    return operator.inject({ method: 'POST', url: `/v1/sites/${siteId}/documents`, payload: { text } });
  }

  /** As ingest-api calls it, with `X-Site-Id: asSite`; null sends no header. */
  async function receipts(siteId: string, asSite: string | null = siteId, query = '') {
    const headers = asSite === null ? {} : { 'x-site-id': asSite };
    return site.inject({ method: 'GET', url: `/internal/sites/${siteId}/receipts${query}`, headers });
  }

  async function ack(siteId: string, receiptId: string, asSite = siteId) {
    return site.inject({ method: 'POST', url: `/internal/sites/${siteId}/receipts/${receiptId}:ack`, headers: { 'x-site-id': asSite } });
  }

  async function review(documentId: string, lineNo: number, body: unknown) {
    return operator.inject({ method: 'POST', url: `/v1/review/${documentId}/${lineNo}`, payload: body as object });
  }

  async function lineCount(): Promise<number> {
    return Number((await pool.query('SELECT count(*) AS n FROM line')).rows[0].n);
  }

  let doc: DocumentView;
  const line = (n: number): LineView => doc.lines.find((l) => l.lineNo === n)!;

  it('answers /health on both APIs', async () => {
    for (const app of [operator, site]) expect((await app.inject({ method: 'GET', url: '/health' })).json()).toEqual({ status: 'UP' });
  });

  it('processes a document: AUTO lines are READY, the rest wait for review', async () => {
    const response = await submit('site-a', DOCUMENT);
    expect(response.statusCode).toBe(201);
    doc = response.json();
    expect(doc).toMatchObject({ documentId: documentIdOf('site-a', DOCUMENT), siteId: 'site-a', model: 'fake', promptVersion: 'extract-v2+match-v1' });
    // What decided it is stored with it: the threshold, and no usage, since the fake model reports none.
    expect(doc).toMatchObject({ threshold: 0.9, usage: null });
    expect(doc.lines.map((l) => [l.matchedSku, l.quantity, l.decision, l.receiptStatus])).toEqual([
      ['SKU-75', 4, 'AUTO', 'READY'],
      ['SKU-84', 6, 'REVIEW', 'NONE'],
      [null, null, 'REVIEW', 'NONE'],
    ]);
    expect(doc.lines.map((l) => l.receiptId)).toEqual([1, 2, 3].map((n) => receiptIdOf(doc.documentId, n)));
    expect((await operator.inject({ method: 'GET', url: `/v1/documents/${doc.documentId}` })).json()).toEqual(doc);
  });

  // M8.4's done-when (a): the same document twice creates no new receipts.
  it('returns the first result for the same document, even with different whitespace, and creates nothing', async () => {
    const before = await lineCount();
    const again = await submit('site-a', `  ${DOCUMENT.replaceAll('\n', '\n\n  ')}  `);
    expect(again.statusCode).toBe(200);
    expect(again.json()).toEqual(doc);
    expect(await lineCount()).toBe(before);
    expect((await receipts('site-a')).json()).toEqual({ receipts: [{ receiptId: line(1).receiptId, sku: 'SKU-75', quantity: 4 }] });
  });

  it('treats the same text for another site as another document', async () => {
    const other = await submit('site-b', DOCUMENT);
    expect(other.statusCode).toBe(201);
    expect(other.json().documentId).not.toBe(doc.documentId);
    expect((await receipts('site-b')).json().receipts).toHaveLength(1);
  });

  it('refuses unknown sites and empty documents', async () => {
    expect((await submit('site-z', DOCUMENT)).statusCode).toBe(404);
    expect((await submit('site-a', '   ')).statusCode).toBe(400);
    expect((await operator.inject({ method: 'POST', url: '/v1/sites/site-a/documents', payload: { text: 'x', extra: 1 } })).statusCode).toBe(400);
    expect((await operator.inject({ method: 'GET', url: '/v1/documents/nope' })).statusCode).toBe(404);
  });

  it('lists lines waiting for review, oldest first, by site', async () => {
    const queue = (await operator.inject({ method: 'GET', url: '/v1/review?siteId=site-a' })).json().lines;
    expect(queue.map((l: { documentId: string; lineNo: number }) => [l.documentId, l.lineNo])).toEqual([[doc.documentId, 2], [doc.documentId, 3]]);
    const all = (await operator.inject({ method: 'GET', url: '/v1/review' })).json().lines;
    expect(all).toHaveLength(4);
    expect((await operator.inject({ method: 'GET', url: '/v1/review?siteId=site-z' })).statusCode).toBe(404);
  });

  it('accepts, corrects and rejects lines, once each', async () => {
    // Line 3 has no match, so it can't be accepted as is.
    expect((await review(doc.documentId, 3, { action: 'ACCEPT' })).statusCode).toBe(400);
    expect((await review(doc.documentId, 3, { action: 'CORRECT', sku: 'SKU-999', quantity: 1 })).statusCode).toBe(400);
    expect((await review(doc.documentId, 3, { action: 'CORRECT', sku: 'SKU-75', quantity: 0 })).statusCode).toBe(400);
    expect((await review(doc.documentId, 3, { action: 'MAYBE' })).statusCode).toBe(400);
    expect((await review(doc.documentId, 9, { action: 'REJECT' })).statusCode).toBe(404);

    const accepted = await review(doc.documentId, 2, { action: 'ACCEPT' });
    expect(accepted.json()).toMatchObject({ decision: 'ACCEPTED', receiptStatus: 'READY', matchedSku: 'SKU-84', quantity: 6 });
    const corrected = await review(doc.documentId, 3, { action: 'CORRECT', sku: 'SKU-5', quantity: 2 });
    expect(corrected.json()).toMatchObject({ decision: 'CORRECTED', receiptStatus: 'READY', matchedSku: 'SKU-5', quantity: 2 });

    // M8.4: a line already decided gets 409, including an AUTO one.
    for (const n of [1, 2, 3]) expect((await review(doc.documentId, n, { action: 'REJECT' })).statusCode).toBe(409);

    const ready = (await receipts('site-a')).json().receipts;
    expect(ready.map((r: { sku: string }) => r.sku)).toEqual(['SKU-75', 'SKU-84', 'SKU-5']);
  });

  it('only lets a site read and ack its own receipts', async () => {
    expect((await receipts('site-a', 'site-b')).statusCode).toBe(403);
    expect((await receipts('site-a', null)).statusCode).toBe(403);
    expect((await ack('site-a', line(1).receiptId, 'site-b')).statusCode).toBe(403);
    // Site B asking for Site A's receipt as itself finds nothing.
    expect((await ack('site-b', line(1).receiptId)).statusCode).toBe(404);
  });

  it('acks a receipt once and treats a repeat ack as a no-op', async () => {
    expect((await ack('site-a', line(1).receiptId)).statusCode).toBe(204);
    expect((await ack('site-a', line(1).receiptId)).statusCode).toBe(204);
    expect((await receipts('site-a')).json().receipts.map((r: { sku: string }) => r.sku)).toEqual(['SKU-84', 'SKU-5']);
    expect((await ack('site-a', '00000000-0000-5000-8000-000000000000')).statusCode).toBe(404);
    expect((await ack('site-a', 'not-a-uuid')).statusCode).toBe(404);
    const applied = (await operator.inject({ method: 'GET', url: `/v1/documents/${doc.documentId}` })).json().lines[0];
    expect(applied).toMatchObject({ receiptStatus: 'APPLIED' });
    expect(applied.appliedAt).not.toBeNull();
  });

  it('caps a receipt page at 50 and refuses a bad limit', async () => {
    expect((await receipts('site-a', 'site-a', '?limit=1')).json().receipts).toHaveLength(1);
    expect((await receipts('site-a', 'site-a', '?limit=500')).statusCode).toBe(200);
    expect((await receipts('site-a', 'site-a', '?limit=0')).statusCode).toBe(400);
    expect((await receipts('site-a', 'site-a', '?limit=x')).statusCode).toBe(400);
  });

  // M8.4's done-when (d): a model outage sends every line to REVIEW.
  it('sends every line to review when the model is unavailable, and makes nothing READY', async () => {
    const text = 'PACKING SLIP PS-OUTAGE\n3 box Nitrile gloves, powder-free, medium\n2 roll Packing tape, clear';
    const response = await submit('site-b', text);
    expect(response.statusCode).toBe(201);
    const outage: DocumentView = response.json();
    expect(outage.model).toBe('fake');
    expect(outage.lines).toHaveLength(3);
    for (const l of outage.lines) {
      expect(l).toMatchObject({ extracted: null, matchedSku: null, confidence: null, decision: 'REVIEW', receiptStatus: 'NONE', reviewReason: 'extraction: unavailable' });
    }
    const ready = (await receipts('site-b')).json().receipts.map((r: { receiptId: string }) => r.receiptId);
    expect(ready.some((id: string) => outage.lines.some((l) => l.receiptId === id))).toBe(false);
  });
});
