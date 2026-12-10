import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { z } from 'zod';
import type { CatalogItem } from '../src/catalog.ts';
import { computeQuantity, normalizeUnit, parseCount, parsePackSize } from '../src/quantity.ts';

const GLOVES_PAIR: CatalogItem = { sku: 'SKU-5', description: 'Chemical-resistant gloves, nitrile, 330 mm, medium', unit: 'pair', packSize: 12 };
const GLOVES_BOX: CatalogItem = { sku: 'SKU-75', description: 'Nitrile gloves, powder-free, medium', unit: 'box', packSize: 10 };
const SCREWS: CatalogItem = { sku: 'SKU-X', description: 'Wood screws', unit: 'box of 100', packSize: 20 };
const BOLTS_EACH: CatalogItem = { sku: 'SKU-Y', description: 'Machine bolts', unit: 'each', packSize: 50 };

function quantity(count: string, unit: string, packSize: string | null, item: CatalogItem) {
  return computeQuantity({ count, unit, packSize }, item);
}

describe('parseCount', () => {
  it.each([
    ['2', 2], [' 24 ', 24], ['1,000', 1000], ['two', 2], ['Twelve', 12], ['a dozen', 12],
  ])('reads %j as %i', (text, expected) => {
    expect(parseCount(text)).toBe(expected);
  });

  it.each(['2.5', '1,00', '-3', 'some', '2 cases', '', '99999999999999999999'])('rejects %j', (text) => {
    expect(parseCount(text)).toBeNull();
  });
});

describe('parsePackSize', () => {
  it.each([
    ['12', 12], ['12ct', 12], ['12 ct', 12], ['case/12', 12], ['12/cs', 12], ['12 per case', 12], ['pack of 100', 100], ['dozen', 12], ['1,000', 1000],
  ])('reads %j as %i', (text, expected) => {
    expect(parsePackSize(text)).toBe(expected);
  });

  it.each(['4 x 6', '2.5 kg', 'assorted', ''])('rejects %j', (text) => {
    expect(parsePackSize(text)).toBeNull();
  });
});

describe('normalizeUnit', () => {
  it.each([
    ['cases', 'case'], ['CS', 'case'], ['ctn', 'case'], ['ea', 'each'], ['pcs', 'each'], ['Boxes', 'box'], ['box of 100', 'box'],
    ['rolls', 'roll'], ['pr.', 'pair'], ['dz', 'dozen'], ['glass', 'glass'],
  ])('reads %j as %j', (unit, expected) => {
    expect(normalizeUnit(unit)).toBe(expected);
  });
});

describe('computeQuantity', () => {
  // M8.3's done-when: "2 cases of 12" becomes 24.
  it('multiplies cases by the units per case: 2 cases of 12 is 24', () => {
    expect(quantity('2', 'cases', '12', GLOVES_PAIR)).toEqual({ ok: true, quantity: 24 });
  });

  it('uses the catalog units per case when the line gives none', () => {
    expect(quantity('3', 'cs', null, GLOVES_BOX)).toEqual({ ok: true, quantity: 30 });
  });

  it('takes the count when the line counts in the catalog unit', () => {
    expect(quantity('7', 'pairs', null, GLOVES_PAIR)).toEqual({ ok: true, quantity: 7 });
    expect(quantity('4', 'bx', '100', SCREWS)).toEqual({ ok: true, quantity: 4 });
  });

  it('multiplies dozens of an item counted each', () => {
    expect(quantity('2', 'dozen', null, BOLTS_EACH)).toEqual({ ok: true, quantity: 24 });
  });

  it('reads a count written as a word', () => {
    expect(quantity('two', 'case', 'case/12', GLOVES_PAIR)).toEqual({ ok: true, quantity: 24 });
  });

  it.each([
    ['a case size that contradicts the catalog', '2', 'case', '24', GLOVES_PAIR],
    ['a box size that contradicts the catalog', '2', 'box', '50', SCREWS],
    ['a unit it cannot convert', '200', 'each', null, SCREWS],
    ['dozens of something not counted each', '2', 'dozen', null, GLOVES_PAIR],
    ['a count that is not a whole number', '1.5', 'case', null, GLOVES_PAIR],
    ['a pack size that does not parse', '2', 'case', '4 x 6', GLOVES_PAIR],
    ['zero', '0', 'pair', null, GLOVES_PAIR],
  ])('fails on %s, so the line goes to review', (_why, count, unit, packSize, item) => {
    expect(quantity(count, unit, packSize, item)).toMatchObject({ ok: false });
  });
});

// The cases intake-kotlin runs too (SPEC 6.9).
const QuantityCases = z.object({
  cases: z.array(z.object({
    why: z.string(),
    item: z.object({ unit: z.string(), packSize: z.number().int().positive().nullable() }),
    count: z.string(),
    unit: z.string(),
    packSize: z.string().nullable(),
    quantity: z.number().int().positive().nullable(),
  })).min(1),
});
const { cases } = QuantityCases.parse(JSON.parse(readFileSync(new URL('../contract/quantity-cases.json', import.meta.url), 'utf8')));

describe('shared quantity cases', () => {
  it.each(cases.map((c) => [c.why, c] as const))('%s', (_why, c) => {
    const result = quantity(c.count, c.unit, c.packSize, { sku: 'SKU-T', description: 'test item', ...c.item });
    expect(result).toMatchObject(c.quantity === null ? { ok: false } : { ok: true, quantity: c.quantity });
  });
});
