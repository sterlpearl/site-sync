import { z } from 'zod';
import { DEFAULT_MODEL } from './anthropic-llm.ts';

/** intake-service's configuration, from the environment (SPEC 6.8). */
const Config = z.object({
  DATABASE_URL: z.string().min(1),
  INTAKE_SITES: z
    .string()
    .default('site-a,site-b')
    .transform((s) => s.split(',').map((site) => site.trim()).filter((site) => site.length > 0))
    .pipe(z.array(z.string()).min(1)),
  // anthropic (default) or fake (fixtures, for tests and drills). The SDK reads ANTHROPIC_API_KEY itself.
  INTAKE_LLM: z.enum(['anthropic', 'fake']).default('anthropic'),
  INTAKE_MODEL: z.string().min(1).default(DEFAULT_MODEL),
  // A line is READY automatically only at or above this confidence (SPEC 6.8, 9.16). The M8.5 sweep sets it.
  // An empty value (compose passes one when .env doesn't set it) means the default, never 0.
  INTAKE_AUTO_ACCEPT_THRESHOLD: z.preprocess((v) => (v === '' ? undefined : v), z.coerce.number().min(0).max(1).default(0.95)),
  INTAKE_OPERATOR_PORT: z.coerce.number().int().positive().default(3000),
  INTAKE_SITE_PORT: z.coerce.number().int().positive().default(3001),
});

export type Config = z.infer<typeof Config>;

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  return Config.parse(env);
}
