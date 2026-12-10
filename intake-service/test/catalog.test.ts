import { PostgreSqlContainer, type StartedPostgreSqlContainer } from '@testcontainers/postgresql';
import pg from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { nearest, readCatalog, seedCatalog, type CatalogItem } from '../src/catalog.ts';
import { createPool, migrate, vectorSchema } from '../src/db.ts';
import { Embedder, toVector } from '../src/embeddings.ts';

// M8.1's done-when: a nearest-neighbor query on each SKU's own description returns that SKU first.
describe('catalog', () => {
  let container: StartedPostgreSqlContainer;
  let pool: pg.Pool;
  let embedder: Embedder;
  let catalog: CatalogItem[];

  beforeAll(async () => {
    [container, embedder, catalog] = await Promise.all([
      new PostgreSqlContainer('pgvector/pgvector:pg16').start(),
      Embedder.load(),
      readCatalog(),
    ]);
    await migrate(container.getConnectionUri());
    pool = createPool(container.getConnectionUri());
    await seedCatalog(pool, embedder, catalog);
  });

  afterAll(async () => {
    await pool?.end();
    await embedder?.dispose();
    await container?.stop();
  });

  it('has about 200 synthetic SKUs, each with a distinct description', () => {
    expect(catalog.length).toBeGreaterThanOrEqual(190);
    expect(catalog.length).toBeLessThanOrEqual(210);
  });

  it('finds every SKU first from its own description', async () => {
    const queries = await embedder.embed(catalog.map((item) => item.description));
    const misses: string[] = [];
    for (const [index, item] of catalog.entries()) {
      const [first] = await nearest(pool, queries[index] ?? [], 5);
      if (first?.sku !== item.sku) misses.push(`${item.sku} -> ${first?.sku}`);
    }
    expect(misses).toEqual([]);
  });

  it('returns five candidates, nearest first, with their catalog fields', async () => {
    const [query] = await embedder.embed(['nitrile gloves medium']);
    const candidates = await nearest(pool, query ?? [], 5);
    expect(candidates).toHaveLength(5);
    expect(candidates.map((c) => c.distance)).toEqual([...candidates.map((c) => c.distance)].sort((a, b) => a - b));
    expect(candidates[0]).toMatchObject({ description: 'Nitrile gloves, powder-free, medium', unit: 'box', packSize: 10 });
  });

  it('can migrate and seed again without changing anything', async () => {
    await migrate(container.getConnectionUri());
    await seedCatalog(pool, embedder, catalog);
    const { rows } = await pool.query('SELECT count(*)::int AS n FROM sku_catalog');
    expect(rows[0]).toEqual({ n: catalog.length });
  });

  it('keeps its tables in schema intake', async () => {
    const { rows } = await pool.query(
      `SELECT table_schema, table_name FROM information_schema.tables
       WHERE table_name IN ('sku_catalog', 'pgmigrations') ORDER BY table_name`,
    );
    expect(rows).toEqual([
      { table_schema: 'intake', table_name: 'pgmigrations' },
      { table_schema: 'intake', table_name: 'sku_catalog' },
    ]);
  });
});

// pgvector exists once per database; when intake-kotlin created it first, it lives in intake_kt (SPEC 6.8, 6.9).
describe('pgvector in another schema', () => {
  let container: StartedPostgreSqlContainer;
  let pool: pg.Pool;

  beforeAll(async () => {
    container = await new PostgreSqlContainer('pgvector/pgvector:pg16').start();
    const setup = new pg.Client({ connectionString: container.getConnectionUri() });
    await setup.connect();
    await setup.query('CREATE SCHEMA intake_kt; CREATE EXTENSION vector SCHEMA intake_kt');
    await setup.end();
    pool = createPool(container.getConnectionUri(), await migrate(container.getConnectionUri()));
  });

  afterAll(async () => {
    await pool?.end();
    await container?.stop();
  });

  it('migrates and searches with the extension where it already is', async () => {
    expect(await vectorSchema(container.getConnectionUri())).toBe('intake_kt');
    const unit = (i: number) => Array.from({ length: 384 }, (_, j) => (j === i ? 1 : 0));
    for (const [i, sku] of ['SKU-A', 'SKU-B'].entries()) {
      await pool.query('INSERT INTO sku_catalog VALUES ($1, $1, $2, NULL, $3::vector)', [sku, 'each', toVector(unit(i))]);
    }
    expect((await nearest(pool, unit(1), 2)).map((c) => c.sku)).toEqual(['SKU-B', 'SKU-A']);
    const { rows } = await pool.query(`SELECT table_schema FROM information_schema.tables WHERE table_name = 'sku_catalog'`);
    expect(rows).toEqual([{ table_schema: 'intake' }]);
  });
});
