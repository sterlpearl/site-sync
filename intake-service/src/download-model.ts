// npm run download-model: fetches the embedding model into transformers.js's cache, so the Docker
// image has it and never downloads at runtime.
import { Embedder, EMBEDDING_MODEL } from './embeddings.ts';

const embedder = await Embedder.load();
await embedder.embed(['warm-up']);
await embedder.dispose();
console.log(`Cached ${EMBEDDING_MODEL}`);
