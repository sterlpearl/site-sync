import { readdir, readFile } from 'node:fs/promises';
import { z } from 'zod';

/**
 * One line a correct intake must find in a golden document (SPEC 8, M8.5). `sku` null means no
 * catalog SKU fits, so the line must go to review with no match; it then has no quantity either.
 * Freight, tax, totals, headers and addresses are not expected lines at all.
 */
/**
 * The fields as the line writes them, which extraction is graded on: the count, the unit in canonical
 * form (singular and unabbreviated: "case" for "cs" or "ctn", "dozen" for "doz") and the pack size,
 * or null when the line states none.
 */
export const ExpectedFields = z
  .object({
    count: z.number().int().positive(),
    unit: z.string().regex(/^[a-z]+$/),
    packSize: z.number().int().positive().nullable(),
  })
  .strict();
export type ExpectedFields = z.infer<typeof ExpectedFields>;

export const ExpectedLine = z
  .object({
    rawText: z.string().min(1),
    sku: z.string().min(1).nullable(),
    quantity: z.number().int().positive().nullable(),
    // Optional: generated lines always have it, hand-written ones may.
    fields: ExpectedFields.optional(),
  })
  .strict()
  .refine((line) => (line.sku === null) === (line.quantity === null), 'a line has a sku and a quantity, or neither');
export type ExpectedLine = z.infer<typeof ExpectedLine>;

/** A golden document: its text and the lines intake should get from it, with SKU and quantity. */
export const GoldenCase = z
  .object({
    id: z.string().regex(/^(gen|hand)-\d{3}$/),
    // generated: by evals/generate.ts; hand-written: by a person (SPEC 9.18: never by an LLM).
    source: z.enum(['generated', 'hand-written']),
    siteId: z.enum(['site-a', 'site-b']),
    text: z.string().min(1),
    expected: z.array(ExpectedLine),
    // Optional, for hand-written cases: what makes this one hard.
    notes: z.string().optional(),
  })
  .strict()
  .refine((c) => c.id.startsWith('gen-') === (c.source === 'generated'), 'gen-NNN files are generated, hand-NNN files hand-written')
  .refine((c) => c.expected.every((line) => c.text.split('\n').includes(line.rawText)), 'every expected rawText is a whole line of the text');
export type GoldenCase = z.infer<typeof GoldenCase>;

export const GOLDEN_DIR = new URL('./golden/', import.meta.url);

/** Every case in evals/golden/, sorted by id. Throws on any file that doesn't match the format. */
export async function readGolden(dir: URL = GOLDEN_DIR): Promise<GoldenCase[]> {
  const files = (await readdir(dir)).filter((name) => name.endsWith('.json')).sort();
  return Promise.all(
    files.map(async (name) => {
      const parsed = GoldenCase.safeParse(JSON.parse(await readFile(new URL(name, dir), 'utf8')));
      if (!parsed.success) throw new Error(`${name}: ${z.prettifyError(parsed.error)}`);
      if (`${parsed.data.id}.json` !== name) throw new Error(`${name}: id is ${parsed.data.id}`);
      return parsed.data;
    }),
  );
}
