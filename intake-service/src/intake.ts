import type pg from 'pg';
import { nearest, type Candidate } from './catalog.ts';
import type { Embedder } from './embeddings.ts';
import { extractLines, MODEL_BUDGET_MS, ModelBudget, type ExtractedLine } from './extraction.ts';
import type { LlmClient } from './llm.ts';
import { matchLine } from './matching.ts';
import { EXTRACT_PROMPT_VERSION, MATCH_PROMPT_VERSION } from './prompts.ts';
import { computeQuantity } from './quantity.ts';

/** Stored with each document (SPEC 6.8): both prompts that produced its result. */
export const PROMPT_VERSION = `${EXTRACT_PROMPT_VERSION}+${MATCH_PROMPT_VERSION}`;

/** AUTO: READY with no person (SPEC 9.16). REVIEW: waits for a person. */
export type Decision = 'AUTO' | 'REVIEW';

export interface ProcessedLine {
  lineNo: number;
  rawText: string;
  /** What the model read, or null when extraction failed and the line is the document's own. */
  extracted: ExtractedLine | null;
  candidates: Candidate[];
  matchedSku: string | null;
  /** The model's confidence in its pick (or in no match); null when there was no usable pick. */
  confidence: number | null;
  /** In the catalog item's unit; null when there's no match or it didn't compute cleanly. */
  quantity: number | null;
  decision: Decision;
  /** Why the line waits for a person, for the reviewer; null for AUTO. */
  reviewReason: string | null;
}

export interface ProcessedDocument {
  /** Every model that answered, in order of first answer (a fallback model can answer some calls). */
  models: string[];
  promptVersion: string;
  lines: ProcessedLine[];
}

export interface IntakeDeps {
  pool: pg.Pool;
  embedder: Embedder;
  llm: LlmClient;
}

/**
 * Steps 1 to 5 of SPEC 6.8: extract the lines, find candidate SKUs, let the model pick one, compute
 * the quantity, and decide. All model calls share one budget (60s). Nothing is stored here (M8.4).
 */
export async function processDocument(
  deps: IntakeDeps,
  text: string,
  threshold: number,
  budget: ModelBudget = new ModelBudget(MODEL_BUDGET_MS),
): Promise<ProcessedDocument> {
  const models: string[] = [];
  const saw = (model: string | null): void => {
    if (model !== null && !models.includes(model)) models.push(model);
  };

  const extraction = await extractLines(deps.llm, text, budget);
  saw(extraction.model);
  if (extraction.status === 'review') {
    const reason = `extraction: ${extraction.reason}`;
    return {
      models,
      promptVersion: PROMPT_VERSION,
      lines: extraction.lines.map((line, index) => ({
        lineNo: index + 1,
        rawText: line.rawText,
        extracted: null,
        candidates: [],
        matchedSku: null,
        confidence: null,
        quantity: null,
        decision: 'REVIEW',
        reviewReason: reason,
      })),
    };
  }

  const embeddings = await deps.embedder.embed(extraction.lines.map((line) => line.description));
  const lines = await Promise.all(
    extraction.lines.map(async (line, index): Promise<ProcessedLine> => {
      const candidates = await nearest(deps.pool, embeddings[index] ?? [], 5);
      const match = await matchLine(deps.llm, line, candidates, budget);
      saw(match.model);
      const base = { lineNo: index + 1, rawText: line.rawText, extracted: line, candidates };
      if (match.status === 'review') {
        const reviewReason = `match: ${match.reason}`;
        return { ...base, matchedSku: null, confidence: null, quantity: null, decision: 'REVIEW', reviewReason };
      }
      const item = candidates.find((c) => c.sku === match.sku);
      const quantity = item === undefined ? null : computeQuantity(line, item);
      const decided = decide({ matched: item !== undefined, confidence: match.confidence, quantity }, threshold);
      return {
        ...base,
        matchedSku: item?.sku ?? null,
        confidence: match.confidence,
        quantity: quantity?.ok === true ? quantity.quantity : null,
        ...decided,
      };
    }),
  );
  return { models, promptVersion: PROMPT_VERSION, lines };
}

/**
 * AUTO only when there's a match, its confidence is at least the threshold, and the quantity computed
 * cleanly (SPEC 6.8, 9.16). A line with no match goes to review: a person may know the SKU.
 */
export function decide(
  line: { matched: boolean; confidence: number; quantity: { ok: true } | { ok: false; reason: string } | null },
  threshold: number,
): { decision: Decision; reviewReason: string | null } {
  if (!line.matched) return { decision: 'REVIEW', reviewReason: 'no catalog SKU matches' };
  if (line.quantity === null || !line.quantity.ok) {
    return { decision: 'REVIEW', reviewReason: `quantity: ${line.quantity?.ok === false ? line.quantity.reason : 'not computed'}` };
  }
  if (line.confidence < threshold) return { decision: 'REVIEW', reviewReason: `confidence ${line.confidence} is below ${threshold}` };
  return { decision: 'AUTO', reviewReason: null };
}
