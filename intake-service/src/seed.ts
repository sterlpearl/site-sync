// npm run seed: migrates, then loads seed/catalog.json into intake.sku_catalog with embeddings.
// Safe to run again; compose runs it before every start.
import { readCatalog, seedCatalog } from './catalog.ts';
import { loadConfig } from './config.ts';
import { createPool, migrate } from './db.ts';
import { Embedder } from './embeddings.ts';

const config = loadConfig();
const vector = await migrate(config.DATABASE_URL);
const pool = createPool(config.DATABASE_URL, vector);
const embedder = await Embedder.load();
try {
  const items = await readCatalog();
  await seedCatalog(pool, embedder, items);
  console.log(`Seeded ${items.length} catalog items`);
} finally {
  await embedder.dispose();
  await pool.end();
}
