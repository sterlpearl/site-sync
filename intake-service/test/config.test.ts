import { describe, expect, it } from 'vitest';
import { loadConfig } from '../src/config.ts';

describe('config', () => {
  it('defaults the sites and ports', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x' })).toEqual({
      DATABASE_URL: 'postgres://x',
      INTAKE_SITES: ['site-a', 'site-b'],
      INTAKE_OPERATOR_PORT: 3000,
      INTAKE_SITE_PORT: 3001,
    });
  });

  it('reads a site list and refuses an empty one', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_SITES: ' site-a , site-c ' }).INTAKE_SITES).toEqual(['site-a', 'site-c']);
    expect(() => loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_SITES: ' , ' })).toThrow();
  });

  it('needs DATABASE_URL', () => {
    expect(() => loadConfig({})).toThrow();
  });
});
