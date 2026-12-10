import { createHash } from 'node:crypto';
import type pg from 'pg';
import { z } from 'zod';
import type { Candidate } from './catalog.ts';
import type { ExtractedLine } from './extraction.ts';
import type { ProcessedDocument } from './intake.ts';
import type { ModelUsage } from './llm.ts';

export type LineDecision = 'AUTO' | 'REVIEW' | 'ACCEPTED' | 'CORRECTED' | 'REJECTED';
export type ReceiptStatus = 'NONE' | 'READY' | 'APPLIED';

/** SPEC 6.8: SHA-256 of the site ID and the text with whitespace normalized, so a resubmission finds the first result. */
export function documentIdOf(siteId: string, text: string): string {
  const normalized = text.trim().split(/\s+/).join(' ');
  return createHash('sha256').update(`${siteId}\n${normalized}`).digest('hex');
}

/** Namespace for receipt IDs (a fixed random UUID, so the IDs never change). */
const RECEIPT_NAMESPACE = 'f4b0d6a2-3c1e-4e8b-9a57-2d6c1b0e8f13';

/** SPEC 6.8: UUIDv5 of the document ID and the line number, so every retry names the same receipt (9.17). */
export function receiptIdOf(documentId: string, lineNo: number): string {
  const namespace = Buffer.from(RECEIPT_NAMESPACE.replaceAll('-', ''), 'hex');
  const hash = createHash('sha1').update(namespace).update(`${documentId}:${lineNo}`).digest();
  const bytes = hash.subarray(0, 16);
  bytes[6] = ((bytes[6] ?? 0) & 0x0f) | 0x50; // version 5
  bytes[8] = ((bytes[8] ?? 0) & 0x3f) | 0x80; // RFC 4122 variant
  const hex = bytes.toString('hex');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export interface LineView {
  lineNo: number;
  rawText: string;
  extracted: ExtractedLine | null;
  candidates: Candidate[];
  matchedSku: string | null;
  confidence: number | null;
  quantity: number | null;
  decision: LineDecision;
  reviewReason: string | null;
  receiptId: string;
  receiptStatus: ReceiptStatus;
  decidedAt: string | null;
  appliedAt: string | null;
}

export interface DocumentView {
  documentId: string;
  siteId: string;
  model: string;
  promptVersion: string;
  /** The auto-accept threshold the lines were decided at; null for documents stored before it was recorded. */
  threshold: number | null;
  /** Tokens per model that answered; null when the client reported none (the fake model) or before it was recorded. */
  usage: ModelUsage[] | null;
  createdAt: string;
  lines: LineView[];
}

const LineRow = z.object({
  document_id: z.string(),
  line_no: z.number(),
  raw_text: z.string(),
  extracted: z.custom<ExtractedLine>().nullable(),
  candidates: z.custom<Candidate[]>(),
  matched_sku: z.string().nullable(),
  confidence: z.number().nullable(),
  quantity: z.number().nullable(),
  decision: z.enum(['AUTO', 'REVIEW', 'ACCEPTED', 'CORRECTED', 'REJECTED']),
  review_reason: z.string().nullable(),
  receipt_id: z.string(),
  receipt_status: z.enum(['NONE', 'READY', 'APPLIED']),
  decided_at: z.date().nullable(),
  applied_at: z.date().nullable(),
});

const DocumentRow = z.object({
  document_id: z.string(),
  site_id: z.string(),
  model: z.string(),
  prompt_version: z.string(),
  threshold: z.number().nullable(),
  usage: z.custom<ModelUsage[]>().nullable(),
  created_at: z.date(),
});

function toLine(row: z.infer<typeof LineRow>): LineView {
  return {
    lineNo: row.line_no,
    rawText: row.raw_text,
    extracted: row.extracted,
    candidates: row.candidates,
    matchedSku: row.matched_sku,
    confidence: row.confidence,
    quantity: row.quantity,
    decision: row.decision,
    reviewReason: row.review_reason,
    receiptId: row.receipt_id,
    receiptStatus: row.receipt_status,
    decidedAt: row.decided_at?.toISOString() ?? null,
    appliedAt: row.applied_at?.toISOString() ?? null,
  };
}

export async function findDocument(db: pg.Pool | pg.PoolClient, documentId: string): Promise<DocumentView | null> {
  const doc = await db.query('SELECT document_id, site_id, model, prompt_version, threshold, usage, created_at FROM document WHERE document_id = $1', [documentId]);
  if (doc.rows.length === 0) return null;
  const d = DocumentRow.parse(doc.rows[0]);
  const lines = await db.query('SELECT * FROM line WHERE document_id = $1 ORDER BY line_no', [documentId]);
  return {
    documentId: d.document_id,
    siteId: d.site_id,
    model: d.model,
    promptVersion: d.prompt_version,
    threshold: d.threshold,
    usage: d.usage,
    createdAt: d.created_at.toISOString(),
    lines: z.array(LineRow).parse(lines.rows).map(toLine),
  };
}

/**
 * Stores a processed document and its lines in one transaction. AUTO lines' receipts are READY at
 * once; REVIEW lines wait. If the same document was stored meanwhile, nothing is written and the
 * first result is returned (SPEC 6.8).
 */
export async function saveDocument(
  pool: pg.Pool,
  doc: { documentId: string; siteId: string; text: string; model: string; threshold: number; usage: ModelUsage[] | null },
  processed: ProcessedDocument,
): Promise<DocumentView> {
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    const inserted = await client.query(
      `INSERT INTO document (document_id, site_id, text, model, prompt_version, threshold, usage) VALUES ($1, $2, $3, $4, $5, $6, $7)
       ON CONFLICT (document_id) DO NOTHING`,
      [doc.documentId, doc.siteId, doc.text, doc.model, processed.promptVersion, doc.threshold, doc.usage === null ? null : JSON.stringify(doc.usage)],
    );
    if (inserted.rowCount === 1) {
      for (const line of processed.lines) {
        const ready = line.decision === 'AUTO';
        await client.query(
          `INSERT INTO line (document_id, line_no, raw_text, extracted, candidates, matched_sku, confidence, quantity,
             decision, review_reason, receipt_id, receipt_status, ready_at)
           VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, CASE WHEN $13::boolean THEN now() END)`,
          [
            doc.documentId, line.lineNo, line.rawText,
            line.extracted === null ? null : JSON.stringify(line.extracted), JSON.stringify(line.candidates),
            line.matchedSku, line.confidence, line.quantity, line.decision, line.reviewReason,
            receiptIdOf(doc.documentId, line.lineNo), ready ? 'READY' : 'NONE', ready,
          ],
        );
      }
    }
    await client.query('COMMIT');
  } catch (error) {
    await client.query('ROLLBACK');
    throw error;
  } finally {
    client.release();
  }
  const stored = await findDocument(pool, doc.documentId);
  if (stored === null) throw new Error(`document ${doc.documentId} vanished after saving`);
  return stored;
}

export interface ReviewItem extends LineView {
  documentId: string;
  siteId: string;
}

/** Lines waiting for a person, oldest document first (SPEC 6.8). */
export async function reviewQueue(pool: pg.Pool, siteId: string | undefined): Promise<ReviewItem[]> {
  const result = await pool.query(
    `SELECT l.*, d.site_id FROM line l JOIN document d USING (document_id)
     WHERE l.decision = 'REVIEW' AND ($1::text IS NULL OR d.site_id = $1)
     ORDER BY d.created_at, l.document_id, l.line_no`,
    [siteId ?? null],
  );
  const Row = LineRow.extend({ site_id: z.string() });
  return z.array(Row).parse(result.rows).map((row) => ({ ...toLine(row), documentId: row.document_id, siteId: row.site_id }));
}

export const ReviewAction = z.discriminatedUnion('action', [
  z.object({ action: z.literal('ACCEPT') }).strict(),
  z.object({ action: z.literal('REJECT') }).strict(),
  z.object({ action: z.literal('CORRECT'), sku: z.string().min(1), quantity: z.number().int().positive() }).strict(),
]);
export type ReviewAction = z.infer<typeof ReviewAction>;

export type ReviewResult =
  | { status: 'decided'; line: LineView }
  | { status: 'not-found' }
  | { status: 'conflict'; decision: LineDecision }
  | { status: 'invalid'; message: string };

/**
 * A person's decision on a REVIEW line (SPEC 6.8). ACCEPT keeps the line's match and quantity;
 * CORRECT replaces them with a catalog SKU and a quantity above 0; both make the receipt READY.
 * REJECT leaves it NONE. The update only applies while the line is still REVIEW, so two people
 * deciding at once can't both win: the second gets a conflict.
 */
export async function decideLine(pool: pg.Pool, documentId: string, lineNo: number, action: ReviewAction): Promise<ReviewResult> {
  const current = await pool.query('SELECT matched_sku, quantity, decision FROM line WHERE document_id = $1 AND line_no = $2', [documentId, lineNo]);
  const row = z.object({ matched_sku: z.string().nullable(), quantity: z.number().nullable(), decision: LineRow.shape.decision }).optional().parse(current.rows[0]);
  if (row === undefined) return { status: 'not-found' };
  if (row.decision !== 'REVIEW') return { status: 'conflict', decision: row.decision };

  let update: pg.QueryResult;
  if (action.action === 'REJECT') {
    update = await pool.query(
      `UPDATE line SET decision = 'REJECTED', decided_at = now() WHERE document_id = $1 AND line_no = $2 AND decision = 'REVIEW'`,
      [documentId, lineNo],
    );
  } else if (action.action === 'ACCEPT') {
    if (row.matched_sku === null || row.quantity === null) {
      return { status: 'invalid', message: 'the line has no match or no quantity to accept; use CORRECT with a sku and quantity' };
    }
    update = await pool.query(
      `UPDATE line SET decision = 'ACCEPTED', receipt_status = 'READY', ready_at = now(), decided_at = now()
       WHERE document_id = $1 AND line_no = $2 AND decision = 'REVIEW'`,
      [documentId, lineNo],
    );
  } else {
    const known = await pool.query('SELECT 1 FROM sku_catalog WHERE sku = $1', [action.sku]);
    if (known.rowCount === 0) return { status: 'invalid', message: `sku ${action.sku} is not in the catalog` };
    update = await pool.query(
      `UPDATE line SET decision = 'CORRECTED', matched_sku = $3, quantity = $4, receipt_status = 'READY', ready_at = now(), decided_at = now()
       WHERE document_id = $1 AND line_no = $2 AND decision = 'REVIEW'`,
      [documentId, lineNo, action.sku, action.quantity],
    );
  }
  if (update.rowCount === 0) {
    const now = await pool.query('SELECT decision FROM line WHERE document_id = $1 AND line_no = $2', [documentId, lineNo]);
    return { status: 'conflict', decision: LineRow.shape.decision.parse(now.rows[0]?.decision) };
  }
  const doc = await findDocument(pool, documentId);
  const line = doc?.lines.find((l) => l.lineNo === lineNo);
  if (line === undefined) return { status: 'not-found' };
  return { status: 'decided', line };
}

export interface Receipt {
  receiptId: string;
  sku: string;
  quantity: number;
}

export const MAX_RECEIPTS = 50;

/** The site's READY receipts, oldest first by when they became READY (SPEC 6.8). */
export async function readyReceipts(pool: pg.Pool, siteId: string, limit: number): Promise<Receipt[]> {
  const result = await pool.query(
    `SELECT l.receipt_id, l.matched_sku, l.quantity FROM line l JOIN document d USING (document_id)
     WHERE l.receipt_status = 'READY' AND d.site_id = $1
     ORDER BY l.ready_at, l.receipt_id LIMIT $2`,
    [siteId, Math.min(limit, MAX_RECEIPTS)],
  );
  return z
    .array(z.object({ receipt_id: z.string(), matched_sku: z.string(), quantity: z.number() }))
    .parse(result.rows)
    .map((r) => ({ receiptId: r.receipt_id, sku: r.matched_sku, quantity: r.quantity }));
}

/** Marks the site's receipt APPLIED. Acking an APPLIED receipt is a no-op; one that isn't the site's, or isn't READY, is not found. */
export async function ackReceipt(pool: pg.Pool, siteId: string, receiptId: string): Promise<'acked' | 'not-found'> {
  const result = await pool.query(
    `UPDATE line l SET receipt_status = 'APPLIED', applied_at = COALESCE(l.applied_at, now())
     FROM document d
     WHERE l.document_id = d.document_id AND d.site_id = $1 AND l.receipt_id = $2 AND l.receipt_status IN ('READY', 'APPLIED')`,
    [siteId, receiptId],
  );
  return result.rowCount === 0 ? 'not-found' : 'acked';
}
