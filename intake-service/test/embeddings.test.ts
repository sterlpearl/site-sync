import { readFileSync } from 'node:fs';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { z } from 'zod';
import { Embedder, EMBEDDING_DIMENSIONS, EMBEDDING_MODEL, EMBEDDING_REVISION } from '../src/embeddings.ts';

// The reference vectors intake-kotlin must reproduce (SPEC 6.9, M8.7.2). This keeps them true to this embedder.
const Reference = z.object({
  model: z.string(),
  revision: z.string(),
  cases: z.array(z.object({ text: z.string(), embedding: z.array(z.number()).length(EMBEDDING_DIMENSIONS) })).min(1),
});
const reference = Reference.parse(JSON.parse(readFileSync(new URL('../contract/embedding-reference.json', import.meta.url), 'utf8')));

describe('embedding reference', () => {
  let embedder: Embedder;
  beforeAll(async () => {
    embedder = await Embedder.load();
  });
  afterAll(async () => {
    await embedder?.dispose();
  });

  it('names the model and revision this service loads', () => {
    expect(reference).toMatchObject({ model: EMBEDDING_MODEL, revision: EMBEDDING_REVISION });
  });

  it('matches what this embedder gives, to within 1e-6 per dimension', async () => {
    const vectors = await embedder.embed(reference.cases.map((c) => c.text));
    for (const [i, c] of reference.cases.entries()) {
      const worst = Math.max(...c.embedding.map((v, j) => Math.abs(v - (vectors[i]?.[j] ?? Infinity))));
      expect(worst, c.text).toBeLessThan(1e-6);
    }
  });
});
