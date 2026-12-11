# Golden set (SPEC 8, M8.5)

The documents intake is graded on. Each file is one case, checked by the zod schema in
[`../golden.ts`](../golden.ts):

```json
{
  "id": "hand-001",
  "source": "hand-written",
  "siteId": "site-a",
  "text": "PACKING SLIP PS-1234\nSupplier 3\nShip to: Site A\n\n2 cs Nitrile gloves, powder-free, medium (case/10)\nFreight 12.50",
  "expected": [
    {
      "rawText": "2 cs Nitrile gloves, powder-free, medium (case/10)",
      "sku": "SKU-75",
      "quantity": 20,
      "fields": { "count": 2, "unit": "case", "packSize": 10 }
    }
  ],
  "notes": "optional: what makes this case hard"
}
```

- `text` is the whole document. `expected` lists only the lines that record goods received; freight,
  tax, totals, headers and addresses are not expected lines.
- `rawText` must be one whole line of `text`, exactly.
- `sku` is the catalog SKU (`seed/catalog.json`) the line is, or `null` if no SKU fits. A line with a
  SKU has a `quantity`; a line without one has `"quantity": null`.
- `fields` (optional) is what the line writes, for grading extraction: the `count` as a number, the
  `unit` in canonical form (singular, unabbreviated: `case` for "cs" or "ctn", `dozen` for "doz",
  `each` when the line names none), and the `packSize` the line states, or `null`. Generated lines
  always have it; add it to hand-written lines when you can.
- `quantity` is in the SKU's on-hand unit (the catalog's `unit`). The catalog's `packSize` is how
  many of those units a supplier case holds, so "3 cases" of an item with `packSize` 12 is 36.

## Generated cases: `gen-NNN.json`

About 80 cases from a seeded script, the same every run:

```sh
npm run golden
```

It rewrites every `gen-NNN.json` and leaves `hand-NNN.json` alone. The expected SKUs and quantities
come from what the script chose to write, never from intake's own code. `test/golden.test.ts`
fails if the committed files differ from what the script generates.

## Hand-written cases: `hand-NNN.json`

45 hard cases, written by a person. No LLM writes them (SPEC 9.18). The person writes them in
plain text in [`../hand-cases.txt`](../hand-cases.txt); each `hand-NNN.json` is that text converted
word for word. Change a case in `hand-cases.txt` first, then here.

- **hand-001 to hand-020:** the first set, answered directly with catalog SKUs (format and catalog help
  in [`../hand-cases-worksheet.md`](../hand-cases-worksheet.md)). `fields` added only where the line
  states them clearly.
- **hand-021 to hand-120 (25 of them here):** supplier-style slips answered with the supplier's item
  codes in base units. The person mapped each item code to a catalog SKU or `none` in
  [`../hand-cases-mapping.txt`](../hand-cases-mapping.txt) (help in
  [`../hand-cases-mapping-worksheet.md`](../hand-cases-mapping-worksheet.md)), and the conversion
  divides each quantity by what the catalog unit holds. "Do not receive" lines aren't expected lines.
  No `fields`: the slips state ordered and shipped counts in columns, which the fields format doesn't
  model. 25 of the 100 were picked to cover every trap type, item code, SKU, supplier and site at a
  quarter of the eval cost; the other 75 are kept in
  [`../hand-cases-reserve.txt`](../hand-cases-reserve.txt). The numbers keep their gaps, so each case
  traces back to what was written.

The spec's categories:

- **Near-duplicate SKUs:** items that differ only by size, colour or pack (for example nitrile
  gloves small, medium and large, or packing tape clear and brown).
- **Ambiguous units:** a unit that could mean the on-hand unit or the case ("4 box" of an item stocked
  as "box of 100" and shipped 20 boxes to a case).
- **A quantity inside the description:** numbers that belong to the item, not the count
  ("48 mm x 100 m", "pack of 4", "2-ply").
- **A total line that looks like an item:** "Total items: 12", "12 cartons total".

Number them `hand-001.json` upward, with `"source": "hand-written"`.
