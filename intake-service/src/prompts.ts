import { readFileSync } from 'node:fs';
import { z } from 'zod';

/**
 * The prompts and output schemas are part of the contract both intake implementations share (SPEC 6.9):
 * prompts/<version>.txt and prompts/<version>.schema.json, one text and one schema per version.
 */
export const PROMPTS_DIR = new URL('../prompts/', import.meta.url);

/** A prompt's text, without the file's final newline. */
function promptText(version: string): string {
  return readFileSync(new URL(`${version}.txt`, PROMPTS_DIR), 'utf8').trimEnd();
}

/** A structured-output format with the committed schema. A test checks it is what the zod schema below gives. */
function outputFormat(version: string): { type: 'json_schema'; schema: Record<string, unknown> } {
  const schema = z.record(z.string(), z.unknown()).parse(JSON.parse(readFileSync(new URL(`${version}.schema.json`, PROMPTS_DIR), 'utf8')));
  return { type: 'json_schema', schema };
}

/** Stored with each document, so any result can be traced to the prompt that produced it (SPEC 6.8). */
export const EXTRACT_PROMPT_VERSION = 'extract-v2';

/**
 * What the model returns for a document: one entry per item line, with the numbers copied as written.
 * The model never does arithmetic (SPEC 9.17): code parses `count` and `packSize` and computes the
 * quantity (M8.3). This is also the JSON schema the API constrains the output to.
 */
export const ModelExtraction = z.object({
  lines: z.array(
    z.object({
      rawText: z.string(),
      description: z.string(),
      count: z.string(),
      unit: z.string(),
      packSize: z.string().nullable(),
    }),
  ),
});

export const EXTRACT_SYSTEM_PROMPT = promptText(EXTRACT_PROMPT_VERSION);

/** The JSON schema the API constrains extraction output to, sent as committed (SPEC 6.9). */
export const EXTRACT_OUTPUT_FORMAT = outputFormat(EXTRACT_PROMPT_VERSION);

/** Stored with each document beside EXTRACT_PROMPT_VERSION. */
export const MATCH_PROMPT_VERSION = 'match-v1';

/**
 * What the model returns for one line: a SKU from the candidates it was given, or null for no match,
 * and its confidence. Code checks that the SKU is one of the candidates (SPEC 9.17).
 */
export const ModelMatch = z.object({
  sku: z.string().nullable(),
  confidence: z.number(),
});

export const MATCH_SYSTEM_PROMPT = promptText(MATCH_PROMPT_VERSION);

/** The JSON schema the API constrains match output to, sent as committed (SPEC 6.9). */
export const MATCH_OUTPUT_FORMAT = outputFormat(MATCH_PROMPT_VERSION);

/** The user message for one match: the line and its candidates, as JSON. */
export function matchMessage(
  line: { rawText: string; description: string; unit: string; packSize: string | null },
  candidates: { sku: string; description: string; unit: string; packSize: number | null }[],
): string {
  return JSON.stringify({
    line: { rawText: line.rawText, description: line.description, unit: line.unit, packSize: line.packSize },
    candidates: candidates.map((c) => ({ sku: c.sku, description: c.description, unit: c.unit, unitsPerCase: c.packSize })),
  });
}
