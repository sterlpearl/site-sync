import { pipeline, type FeatureExtractionPipeline } from '@huggingface/transformers';
import { z } from 'zod';

/** all-MiniLM-L6-v2, run locally, so the catalog never leaves the machine (SPEC 6.8). */
export const EMBEDDING_MODEL = 'Xenova/all-MiniLM-L6-v2';
export const EMBEDDING_DIMENSIONS = 384;
/** The Hugging Face commit both intake implementations load (SPEC 6.9), so a new upload can't change vectors. */
export const EMBEDDING_REVISION = '751bff37182d3f1213fa05d7196b954e230abad9';

const Vectors = z.array(z.array(z.number()).length(EMBEDDING_DIMENSIONS));

export class Embedder {
  private readonly extractor: FeatureExtractionPipeline;

  private constructor(extractor: FeatureExtractionPipeline) {
    this.extractor = extractor;
  }

  /** Loads the model, downloading it on first use (the Docker image has it already). */
  static async load(): Promise<Embedder> {
    return new Embedder(await pipeline('feature-extraction', EMBEDDING_MODEL, { dtype: 'fp32', revision: EMBEDDING_REVISION }));
  }

  /** Mean-pooled, normalized embeddings, one per text, so cosine distance compares them. */
  async embed(texts: string[]): Promise<number[][]> {
    if (texts.length === 0) return [];
    const output = await this.extractor(texts, { pooling: 'mean', normalize: true });
    return Vectors.length(texts.length).parse(output.tolist());
  }

  async dispose(): Promise<void> {
    await this.extractor.dispose();
  }
}

/** pgvector's text form, for a `$n::vector` parameter. */
export function toVector(values: number[]): string {
  return `[${values.join(',')}]`;
}
