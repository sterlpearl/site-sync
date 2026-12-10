import { fileURLToPath } from 'node:url';
import pg from 'pg';
import { runner } from 'node-pg-migrate';

export const SCHEMA = 'intake';
const migrationsDir = fileURLToPath(new URL('../migrations', import.meta.url));

/**
 * The schema pgvector lives in. It exists once per database, in the schema of whichever intake service
 * created it first (SPEC 6.8, 6.9); this service creates it in `intake` when no one has yet.
 */
export async function vectorSchema(databaseUrl: string): Promise<string> {
  const client = new pg.Client({ connectionString: databaseUrl });
  await client.connect();
  try {
    const result = await client.query<{ schema: string }>(
      `SELECT extnamespace::regnamespace::text AS schema FROM pg_extension WHERE extname = 'vector'`,
    );
    return result.rows[0]?.schema ?? SCHEMA;
  } finally {
    await client.end();
  }
}

/** Our schema first, then pgvector's when it lives elsewhere, so the vector type and its operators resolve. */
function searchPath(vector: string): string[] {
  return vector === SCHEMA ? [SCHEMA] : [SCHEMA, vector];
}

/** A pool whose connections see schema intake, which this service owns, and pgvector's schema. */
export function createPool(databaseUrl: string, vector: string = SCHEMA): pg.Pool {
  return new pg.Pool({ connectionString: databaseUrl, options: `-c search_path=${searchPath(vector).map((s) => `"${s}"`).join(',')}` });
}

/**
 * Creates schema intake if needed and applies pending migrations, then returns pgvector's schema for
 * createPool. Safe to run from several instances at once.
 */
export async function migrate(databaseUrl: string): Promise<string> {
  const vector = await vectorSchema(databaseUrl);
  await runner({
    databaseUrl,
    dir: migrationsDir,
    direction: 'up',
    schema: searchPath(vector),
    migrationsSchema: SCHEMA,
    createSchema: true,
    migrationsTable: 'pgmigrations',
    checkOrder: true,
    advisoryLockMode: 'wait',
    log: () => {},
  });
  return vectorSchema(databaseUrl);
}
