import { describe, expect, it } from 'vitest';
import { loadConfig } from '../src/config.ts';

describe('config', () => {
  it('defaults the sites and ports', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x' })).toEqual({
      DATABASE_URL: 'postgres://x',
      INTAKE_SITES: ['site-a', 'site-b'],
      INTAKE_LLM: 'anthropic',
      INTAKE_MODEL: 'claude-sonnet-5-5',
      INTAKE_AUTO_ACCEPT_THRESHOLD: 0.95,
      INTAKE_OPERATOR_PORT: 3000,
      INTAKE_SITE_PORT: 3001,
    });
  });

  it('reads a site list and refuses an empty one', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_SITES: ' site-a , site-c ' }).INTAKE_SITES).toEqual(['site-a', 'site-c']);
    expect(() => loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_SITES: ' , ' })).toThrow();
  });

  it('reads the model settings and refuses an unknown client', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_LLM: 'fake', INTAKE_MODEL: 'other-model' })).toMatchObject({
      INTAKE_LLM: 'fake',
      INTAKE_MODEL: 'other-model',
    });
    expect(() => loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_LLM: 'openai' })).toThrow();
  });

  it('reads the threshold and refuses one outside 0 to 1', () => {
    expect(loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_AUTO_ACCEPT_THRESHOLD: '0.8' }).INTAKE_AUTO_ACCEPT_THRESHOLD).toBe(0.8);
    expect(() => loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_AUTO_ACCEPT_THRESHOLD: '1.5' })).toThrow();
    expect(loadConfig({ DATABASE_URL: 'postgres://x', INTAKE_AUTO_ACCEPT_THRESHOLD: '' }).INTAKE_AUTO_ACCEPT_THRESHOLD).toBe(0.95);
  });

  it('needs DATABASE_URL', () => {
    expect(() => loadConfig({})).toThrow();
  });
});
