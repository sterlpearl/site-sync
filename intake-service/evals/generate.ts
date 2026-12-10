/**
 * Writes the generated part of the golden set (SPEC 8, M8.5): about 80 synthetic supplier
 * documents in evals/golden/gen-NNN.json, from the catalog and a fixed seed, so it's the same
 * every run. Run it with `npm run golden`.
 *
 * The expected SKU and quantity of each line come from what this script chose to write, never
 * from intake's own parsing or matching code, so the golden set can grade that code (SPEC 9.18).
 * Catalog semantics: `unit` is the on-hand unit (a box, a "box of 100", a pair...), and `packSize`
 * is how many on-hand units a supplier case holds.
 */
import { readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { z } from 'zod';
import { GOLDEN_DIR, GoldenCase, type ExpectedFields, type ExpectedLine } from './golden.ts';

export const SEED = 20261209;
export const GENERATED_CASES = 80;

const CatalogItem = z.object({ sku: z.string(), description: z.string(), unit: z.string(), packSize: z.number().int().positive() });
type CatalogItem = z.infer<typeof CatalogItem>;

export function readCatalog(): CatalogItem[] {
  const file = new URL('../seed/catalog.json', import.meta.url);
  return z.array(CatalogItem).parse(JSON.parse(readFileSync(file, 'utf8')));
}

/** mulberry32: a small seeded PRNG, so the output depends only on SEED. */
class Random {
  private state: number;

  constructor(seed: number) {
    this.state = seed >>> 0;
  }

  next(): number {
    this.state = (this.state + 0x6d2b79f5) >>> 0;
    let t = this.state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  }

  int(min: number, max: number): number {
    return min + Math.floor(this.next() * (max - min + 1));
  }

  chance(p: number): boolean {
    return this.next() < p;
  }

  pick<T>(items: readonly T[]): T {
    const item = items[Math.floor(this.next() * items.length)];
    if (item === undefined) throw new Error('pick from an empty list');
    return item;
  }
}

/** Items no catalog SKU fits: a correct intake sends them to review with no match. */
const NOT_IN_CATALOG = [
  'Office chair, ergonomic, mesh back',
  'Desk fan, 30 cm, oscillating',
  'Fire extinguisher, CO2, 2 kg',
  'Microwave oven, 20 L',
  'Folding umbrella, navy',
  'Wall clock, 30 cm, battery',
  'Step stool, 2-step, steel',
  'Electric kettle, 1.7 L',
  'Computer monitor, 24 inch',
  'Wireless keyboard, full size',
  'Headset, noise-cancelling',
  'Potted plant, artificial, 60 cm',
  'Door mat, rubber, 60 x 90 cm',
  'Cordless drill, 18 V',
  'Claw hammer, 450 g',
  'Interior paint, white, 5 L',
];

const ABBREVIATIONS: Record<string, string[]> = {
  gloves: ['glv', 'glvs'],
  'powder-free': ['PF', 'pwdr-free'],
  medium: ['med', 'M'],
  large: ['lg', 'L'],
  small: ['sm', 'S'],
  black: ['blk'],
  white: ['wht'],
  yellow: ['yel', 'ylw'],
  blue: ['blu'],
  red: ['rd'],
  clear: ['clr'],
  thermal: ['thrml'],
  shipping: ['shpg', 'ship'],
  labels: ['lbls'],
  storage: ['stor'],
  stackable: ['stack'],
  screws: ['scr'],
  'high-visibility': ['hi-vis', 'HV'],
  countersunk: ['csk'],
  single: ['sgl'],
  batteries: ['batt'],
  cartridge: ['cart', 'ctg'],
  machine: ['mach'],
  washers: ['wshr'],
  marking: ['mkg'],
  nylon: ['nyl'],
  paper: ['ppr'],
  liners: ['lnrs'],
  safety: ['sfty'],
  cable: ['cbl'],
  steel: ['stl'],
  stainless: ['SS'],
};

const UNIT_ABBREVIATIONS: Record<string, string> = { box: 'bx', pack: 'pk', roll: 'rl', pair: 'pr', each: 'ea', bottle: 'btl' };
const NUMBER_WORDS = ['zero', 'one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten', 'eleven', 'twelve'];

type Variant = 'exact' | 'abbreviated' | 'typo' | 'reordered' | 'shouted';

/** The catalog description as a supplier might write it. */
function describe(item: CatalogItem, variant: Variant, random: Random): string {
  const text = item.description;
  switch (variant) {
    case 'exact':
      return text;
    case 'abbreviated': {
      const words = text.split(' ').map((word) => {
        const bare = word.replace(/,$/, '');
        const options = ABBREVIATIONS[bare.toLowerCase()];
        if (options === undefined || random.chance(0.2)) return word;
        return random.pick(options) + (word.endsWith(',') ? ',' : '');
      });
      return random.chance(0.5) ? words.join(' ').replaceAll(',', '') : words.join(' ');
    }
    case 'typo': {
      const words = text.split(' ');
      const candidates = words.map((w, i) => [w, i] as const).filter(([w]) => /^[A-Za-z]{5,}$/.test(w.replace(/,$/, '')));
      if (candidates.length === 0) return text;
      const [word, index] = random.pick(candidates);
      const bare = word.replace(/,$/, '');
      const at = random.int(1, bare.length - 2);
      const kind = random.int(0, 2);
      const changed =
        kind === 0
          ? bare.slice(0, at) + (bare[at + 1] ?? '') + (bare[at] ?? '') + bare.slice(at + 2) // swap two letters
          : kind === 1
            ? bare.slice(0, at) + bare.slice(at + 1) // drop one
            : bare.slice(0, at) + (bare[at] ?? '') + bare.slice(at); // double one
      words[index] = changed + (word.endsWith(',') ? ',' : '');
      return words.join(' ');
    }
    case 'reordered': {
      const parts = text.split(', ');
      if (parts.length < 2) return text;
      const [first, ...rest] = parts;
      return [...rest, first].join(' ');
    }
    case 'shouted':
      return text.toUpperCase().replaceAll(',', '');
  }
}

function baseUnit(unit: string): string {
  return unit.replace(/ of \d+$/, '');
}

function contentsOf(unit: string): number | null {
  const m = / of (\d+)$/.exec(unit);
  return m?.[1] === undefined ? null : Number(m[1]);
}

function plural(unit: string, count: number): string {
  if (count === 1 || unit === 'each') return unit;
  return unit === 'box' ? 'boxes' : `${unit}s`;
}

function countText(count: number, random: Random): string {
  const word = NUMBER_WORDS[count];
  return word !== undefined && count > 1 && random.chance(0.06) ? word : String(count);
}

/** One item line, the quantity in the item's on-hand unit that it means, and the fields as written. */
function itemLine(item: CatalogItem, random: Random): { text: string; quantity: number; fields: ExpectedFields } {
  const desc = describe(item, random.pick<Variant>(['exact', 'exact', 'abbreviated', 'abbreviated', 'typo', 'reordered', 'shouted']), random);
  const base = baseUnit(item.unit);
  const contents = contentsOf(item.unit);
  const kinds = ['unit', 'case'];
  if (base === 'each') kinds.push('dozen');
  const kind = random.pick(kinds);

  if (kind === 'case' && item.packSize > 1) {
    const n = random.int(1, 6);
    const p = item.packSize;
    const cases = n === 1 ? 'case' : 'cases';
    const forms: [string, number | null][] = [
      [`${n} ${cases} ${desc} (case/${p})`, p],
      [`${n} cs ${desc} ${p}/cs`, p],
      [`${n} ${cases} of ${p} ${desc}`, p],
      [`${n} ${cases} ${desc}`, null],
      [`${desc} - ${n} ctn x ${p}`, p],
    ];
    // "12ct" would read as the box's contents for an item counted in boxes of N, so only without them.
    if (contents === null) forms.push([`${n} cs ${desc} ${p}ct`, p]);
    const [text, packSize] = random.pick(forms);
    return { text, quantity: n * p, fields: { count: n, unit: 'case', packSize } };
  }

  if (kind === 'dozen') {
    const d = random.int(1, 5);
    const form = random.pick([`${d} dozen ${desc}`, `${d} doz ${desc}`, `${desc}, ${d} dz`]);
    return { text: form, quantity: d * 12, fields: { count: d, unit: 'dozen', packSize: null } };
  }

  const count = random.int(1, 24);
  const c = countText(count, random);
  const abbr = UNIT_ABBREVIATIONS[base];
  const forms: string[] = [];
  if (contents === null) {
    forms.push(`${c} ${plural(base, count)} ${desc}`, `${desc} - ${c} ${plural(base, count)}`);
    if (abbr !== undefined) forms.push(`${c} ${abbr} ${desc}`);
    if (base === 'each') forms.push(`${c} x ${desc}`, `${desc} x${count}`);
  } else {
    forms.push(`${c} ${plural(base, count)} of ${contents} ${desc}`, `${c} ${abbr ?? base} ${desc} (${contents}ct)`, `${c} ${base}/${contents} ${desc}`);
  }
  // A unit counted in boxes of N states N on every form above; otherwise no pack size is written.
  return { text: random.pick(forms), quantity: count, fields: { count, unit: base, packSize: contents } };
}

function notInCatalogLine(random: Random): { text: string; fields: ExpectedFields } {
  const count = random.int(1, 6);
  const text = random.pick([`${count} x ${random.pick(NOT_IN_CATALOG)}`, `${count} ea ${random.pick(NOT_IN_CATALOG)}`, `${random.pick(NOT_IN_CATALOG)} - ${count}`]);
  return { text, fields: { count, unit: 'each', packSize: null } };
}

function money(random: Random, min: number, max: number): string {
  return (random.int(min * 100, max * 100) / 100).toFixed(2);
}

/** One document: a header, 2 to 6 lines (some not in the catalog), and often freight, tax and totals. */
function generateCase(n: number, catalog: CatalogItem[], random: Random): GoldenCase {
  const siteId = n % 2 === 1 ? 'site-a' : 'site-b';
  const site = siteId === 'site-a' ? 'Site A' : 'Site B';
  const invoice = random.chance(0.35);
  const priced = invoice && random.chance(0.6);
  const coded = random.chance(0.3);

  const header = [
    invoice ? `INVOICE INV-${random.int(10000, 99999)}` : `PACKING SLIP PS-${random.int(1000, 9999)}`,
    `Supplier ${random.int(1, 9)}`,
    `Ship to: ${site}, receiving dock ${random.int(1, 4)}`,
  ];
  if (random.chance(0.7)) header.push(`Date: 2026-11-${String(random.int(1, 28)).padStart(2, '0')}`);
  if (random.chance(0.4)) header.push(`PO ${random.int(100000, 999999)}`);

  const lines: string[] = [];
  const expected: ExpectedLine[] = [];
  const used = new Set<string>();
  const count = random.int(2, 6);
  for (let i = 0; i < count; i++) {
    let text: string;
    let line: ExpectedLine;
    if (random.chance(0.12)) {
      const generated = notInCatalogLine(random);
      text = generated.text;
      line = { rawText: '', sku: null, quantity: null, fields: generated.fields };
    } else {
      let item = random.pick(catalog);
      while (used.has(item.sku)) item = random.pick(catalog);
      used.add(item.sku);
      const generated = itemLine(item, random);
      text = generated.text;
      line = { rawText: '', sku: item.sku, quantity: generated.quantity, fields: generated.fields };
    }
    if (coded) text = `S${random.int(1, 9)}-${String(random.int(1, 9999)).padStart(4, '0')}  ${text}`;
    if (priced) text = `${text}  @ ${money(random, 1, 90)}`;
    if (lines.includes(text)) continue; // the same text twice would make rawText ambiguous
    lines.push(text);
    expected.push({ ...line, rawText: text });
  }

  const footer: string[] = [];
  const cents = (min: number, max: number): number => random.int(min * 100, max * 100);
  let charges = 0;
  if (random.chance(0.5)) {
    const freight = cents(5, 60);
    charges += freight;
    footer.push(`${random.pick(['Freight', 'Shipping & handling', 'Delivery charge'])} ${(freight / 100).toFixed(2)}`);
  }
  if (invoice || random.chance(0.2)) {
    const tax = cents(2, 80);
    charges += tax;
    footer.push(random.pick([`Tax ${random.int(5, 20)}%: `, 'VAT ', 'Sales tax ']) + (tax / 100).toFixed(2));
  }
  if (invoice) {
    const subtotal = cents(50, 900);
    footer.push(`Subtotal ${(subtotal / 100).toFixed(2)}`, `Total ${((subtotal + charges) / 100).toFixed(2)}`);
  }
  if (random.chance(0.25)) footer.push(`Total items: ${lines.length}`);

  const text = [...header, '', ...lines, ...(footer.length > 0 ? ['', ...footer] : [])].join('\n');
  return GoldenCase.parse({ id: `gen-${String(n).padStart(3, '0')}`, source: 'generated', siteId, text, expected });
}

/** The generated cases for a seed. The same seed and catalog always give the same cases. */
export function generateGolden(catalog: CatalogItem[], seed: number = SEED, cases: number = GENERATED_CASES): GoldenCase[] {
  const random = new Random(seed);
  return Array.from({ length: cases }, (_, i) => generateCase(i + 1, catalog, random));
}

export function caseFile(c: GoldenCase): string {
  return `${JSON.stringify(c, null, 2)}\n`;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const dir = fileURLToPath(GOLDEN_DIR);
  // Replace every generated file; hand-written ones are never touched.
  for (const name of readdirSync(dir).filter((f) => /^gen-\d{3}\.json$/.test(f))) rmSync(new URL(name, GOLDEN_DIR));
  const cases = generateGolden(readCatalog());
  for (const c of cases) writeFileSync(new URL(`${c.id}.json`, GOLDEN_DIR), caseFile(c));
  console.log(`Wrote ${cases.length} generated cases to evals/golden/`);
}
