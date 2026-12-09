import { readFile } from 'node:fs/promises';
import type pg from 'pg';
import { z } from 'zod';
import { toVector, type Embedder } from './embeddings.ts';

export const CatalogItem = z.object({
  sku: z.string().min(1),
  description: z.string().min(1),
  unit: z.string().min(1),
  packSize: z.number().int().positive().nullable(),
});
export type CatalogItem = z.infer<typeof CatalogItem>;

const CatalogFile = z
  .array(CatalogItem)
  .min(1)
  .refine((items) => new Set(items.map((i) => i.sku)).size === items.length, 'duplicate sku')
  .refine((items) => new Set(items.map((i) => i.description)).size === items.length, 'duplicate description');

export const CATALOG_FILE = new URL('../seed/catalog.json', import.meta.url);

export async function readCatalog(file: URL = CATALOG_FILE): Promise<CatalogItem[]> {
  return CatalogFile.parse(JSON.parse(await readFile(file, 'utf8')));
}

/** Inserts or updates every item, with its embedding. Running it again changes nothing. */
export async function seedCatalog(pool: pg.Pool, embedder: Embedder, items: CatalogItem[]): Promise<void> {
  const embeddings = await embedder.embed(items.map((i) => i.description));
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    for (const [index, item] of items.entries()) {
      const embedding = embeddings[index];
      if (embedding === undefined) throw new Error(`no embedding for ${item.sku}`);
      await client.query(
        `INSERT INTO sku_catalog (sku, description, unit, pack_size, embedding)
         VALUES ($1, $2, $3, $4, $5::vector)
         ON CONFLICT (sku) DO UPDATE SET description = EXCLUDED.description, unit = EXCLUDED.unit,
           pack_size = EXCLUDED.pack_size, embedding = EXCLUDED.embedding`,
        [item.sku, item.description, item.unit, item.packSize, toVector(embedding)],
      );
    }
    await client.query('COMMIT');
  } catch (error) {
    await client.query('ROLLBACK');
    throw error;
  } finally {
    client.release();
  }
}

export interface Candidate {
  sku: string;
  description: string;
  unit: string;
  packSize: number | null;
  /** Cosine distance: 0 is identical, 2 is opposite. */
  distance: number;
}

const CandidateRow = z.object({
  sku: z.string(),
  description: z.string(),
  unit: z.string(),
  pack_size: z.number().nullable(),
  distance: z.number(),
});

/** The `limit` catalog items nearest to the embedding, nearest first (SPEC 6.8 uses the top 5). */
export async function nearest(pool: pg.Pool, embedding: number[], limit = 5): Promise<Candidate[]> {
  const result = await pool.query(
    `SELECT sku, description, unit, pack_size, embedding <=> $1::vector AS distance
     FROM sku_catalog ORDER BY distance, sku LIMIT $2`,
    [toVector(embedding), limit],
  );
  return z
    .array(CandidateRow)
    .parse(result.rows)
    .map((r) => ({ sku: r.sku, description: r.description, unit: r.unit, packSize: r.pack_size, distance: r.distance }));
}
