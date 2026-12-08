import { fileURLToPath } from 'node:url';
import pg from 'pg';
import { runner } from 'node-pg-migrate';

export const SCHEMA = 'intake';
const migrationsDir = fileURLToPath(new URL('../migrations', import.meta.url));

/** A pool whose connections see only schema intake, which this service owns (SPEC 6.8). */
export function createPool(databaseUrl: string): pg.Pool {
  return new pg.Pool({ connectionString: databaseUrl, options: `-c search_path=${SCHEMA}` });
}

/** Creates schema intake if needed and applies pending migrations. Safe to run from several instances at once. */
export async function migrate(databaseUrl: string): Promise<void> {
  await runner({
    databaseUrl,
    dir: migrationsDir,
    direction: 'up',
    schema: SCHEMA,
    createSchema: true,
    migrationsTable: 'pgmigrations',
    checkOrder: true,
    advisoryLockMode: 'wait',
    log: () => {},
  });
}
