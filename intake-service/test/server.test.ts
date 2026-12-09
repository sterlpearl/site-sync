import { describe, expect, it } from 'vitest';
import { buildOperatorApp, buildSiteApp } from '../src/server.ts';

describe('health', () => {
  it.each([
    ['operator', buildOperatorApp],
    ['site', buildSiteApp],
  ])('the %s API answers /health', async (_name, build) => {
    const app = build();
    const response = await app.inject({ method: 'GET', url: '/health' });
    expect(response.statusCode).toBe(200);
    expect(response.json()).toEqual({ status: 'UP' });
    await app.close();
  });
});
