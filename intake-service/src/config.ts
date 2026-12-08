import { z } from 'zod';

/** intake-service's configuration, from the environment (SPEC 6.8). */
const Config = z.object({
  DATABASE_URL: z.string().min(1),
  INTAKE_SITES: z
    .string()
    .default('site-a,site-b')
    .transform((s) => s.split(',').map((site) => site.trim()).filter((site) => site.length > 0))
    .pipe(z.array(z.string()).min(1)),
  INTAKE_OPERATOR_PORT: z.coerce.number().int().positive().default(3000),
  INTAKE_SITE_PORT: z.coerce.number().int().positive().default(3001),
});

export type Config = z.infer<typeof Config>;

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  return Config.parse(env);
}
