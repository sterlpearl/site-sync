import type { CatalogItem } from './catalog.ts';
import type { ExtractedLine } from './extraction.ts';

/**
 * The on-hand quantity a line adds, in the catalog item's unit, computed in code (SPEC 9.17). The model
 * only copies the numbers as written. Anything this can't convert with certainty fails, and the line
 * goes to review: a wrong quantity made READY changes inventory unnoticed (9.16).
 */
export type QuantityResult = { ok: true; quantity: number } | { ok: false; reason: string };

const NUMBER_WORDS: Record<string, number> = {
  one: 1, two: 2, three: 3, four: 4, five: 5, six: 6, seven: 7, eight: 8, nine: 9, ten: 10,
  eleven: 11, twelve: 12, thirteen: 13, fourteen: 14, fifteen: 15, sixteen: 16, seventeen: 17,
  eighteen: 18, nineteen: 19, twenty: 20, dozen: 12, 'a dozen': 12,
};

/** A whole number written as digits ("24", "1,000") or a small number word ("two", "a dozen"); otherwise null. */
export function parseCount(text: string): number | null {
  const t = text.trim().toLowerCase();
  if (/^\d{1,3}(,\d{3})+$|^\d+$/.test(t)) return toSafeInteger(t.replaceAll(',', ''));
  return NUMBER_WORDS[t] ?? null;
}

/**
 * How many items one pack holds, from phrasings like "12", "12ct", "case/12", "12 per case" or "dozen".
 * Null unless the text holds exactly one whole number (or says dozen): "4 x 6" is too ambiguous.
 */
export function parsePackSize(text: string): number | null {
  const t = text.trim().toLowerCase();
  const numbers = t.match(/\d[\d,]*(\.\d+)?/g) ?? [];
  if (numbers.length === 0) return /\bdozen\b/.test(t) ? 12 : null;
  const [only] = numbers;
  if (numbers.length > 1 || only === undefined || only.includes('.')) return null;
  return parseCount(only);
}

const UNIT_SYNONYMS: Record<string, string> = {
  ea: 'each', each: 'each', pc: 'each', pcs: 'each', piece: 'each', unit: 'each', ct: 'each', count: 'each',
  cs: 'case', case: 'case', ctn: 'case', carton: 'case',
  bx: 'box', box: 'box', boxes: 'box',
  pk: 'pack', pkg: 'pack', pack: 'pack', package: 'pack',
  rl: 'roll', roll: 'roll',
  pr: 'pair', pair: 'pair',
  dz: 'dozen', doz: 'dozen', dozen: 'dozen',
  btl: 'bottle', bottle: 'bottle',
};

/** A unit in one canonical form: lower case, singular, abbreviations expanded, any "of N" dropped. */
export function normalizeUnit(unit: string): string {
  const u = unit.trim().toLowerCase().replace(/\.$/, '').replace(/\s+of\s+\d[\d,]*$/, '');
  const singular = u in UNIT_SYNONYMS || !/[^s]s$/.test(u) ? u : u.slice(0, -1);
  return UNIT_SYNONYMS[singular] ?? singular;
}

/** The N in a catalog unit like "box of 100", or null. */
function contentsOf(unit: string): number | null {
  const m = /\s+of\s+(\d[\d,]*)$/i.exec(unit.trim());
  return m?.[1] === undefined ? null : parseCount(m[1]);
}

/**
 * The quantity in `item.unit`:
 * - the line's unit is the item's unit: the count;
 * - the line counts cases: count x units per case (the line's pack size, else the catalog's; they must agree);
 * - the line counts dozens of an item counted each: count x 12.
 * A pack size on the line that contradicts the catalog, or any other unit, fails.
 */
export function computeQuantity(line: Pick<ExtractedLine, 'count' | 'unit' | 'packSize'>, item: CatalogItem): QuantityResult {
  const count = parseCount(line.count);
  if (count === null) return fail(`count "${line.count}" isn't a whole number`);
  const linePack = line.packSize === null ? null : parsePackSize(line.packSize);
  if (line.packSize !== null && linePack === null) return fail(`pack size "${line.packSize}" doesn't parse`);

  const lineUnit = normalizeUnit(line.unit);
  const itemUnit = normalizeUnit(item.unit);
  let quantity: number;
  if (lineUnit === itemUnit) {
    const contents = contentsOf(item.unit);
    if (linePack !== null && contents !== null && linePack !== contents) {
      return fail(`the line's ${line.unit} holds ${linePack}, the catalog's ${item.unit} holds ${contents}`);
    }
    quantity = count;
  } else if (lineUnit === 'case') {
    if (linePack !== null && item.packSize !== null && linePack !== item.packSize) {
      return fail(`the line's case holds ${linePack}, the catalog's holds ${item.packSize}`);
    }
    const perCase = linePack ?? item.packSize;
    if (perCase === null) return fail('no units per case on the line or in the catalog');
    quantity = count * perCase;
  } else if (lineUnit === 'dozen' && itemUnit === 'each') {
    quantity = count * 12;
  } else {
    return fail(`can't convert "${line.unit}" to "${item.unit}"`);
  }
  if (!Number.isSafeInteger(quantity) || quantity <= 0) return fail(`quantity ${quantity} isn't above 0`);
  return { ok: true, quantity };
}

function toSafeInteger(digits: string): number | null {
  const n = Number(digits);
  return Number.isSafeInteger(n) ? n : null;
}

function fail(reason: string): QuantityResult {
  return { ok: false, reason };
}
