# Hand-written golden cases: worksheet

About 20 hard cases, written by you (SPEC 9.18: no LLM writes them). Write them in
[`hand-cases.txt`](hand-cases.txt) in the plain format below. Claude turns that into
`golden/hand-NNN.json` word for word, checks it against the catalog, and tells you what looks wrong.
You decide every fix.

## Format

```
=== hand-001 site-a
notes: what makes this one hard (optional)
--- document
PACKING SLIP 1234
Ship to: Site A

2 cs Nitrile gloves, powder-free, medium (case/10)
Freight 12.50
--- expected
2 cs Nitrile gloves, powder-free, medium (case/10) => SKU-75 x 20
```

- **The document** is the whole slip, exactly as a supplier might send it. Any style you've seen in
  real life is good: odd abbreviations, item codes, prices, columns, typos.
- **Expected** has one line per item received: the line copied exactly from the document, then `=>`,
  then the SKU and the quantity in the catalog's unit (`SKU-75 x 20`), or `none` if no catalog item
  fits. Leave out freight, tax, totals, headers and addresses.
- **Quantity rules:** the catalog `unit` is what a site counts. The case size is how many of those
  units one supplier case holds. So 2 cases of SKU-75 (unit `box`, case 10) is 20, and "4 box" of
  SKU-75 is 4.
- Aim for about 5 per category below, across both sites.

## 1. Near-duplicate SKUs

Items that differ only by size, colour, length or spec. Write lines where the difference is easy to
miss, abbreviated or stated in a different form ("med", "XL", "M10", "1.5 m").

| Family | SKUs (unit, case size) |
|---|---|
| Nitrile gloves, powder-free | SKU-74 small, SKU-75 medium, SKU-76 large, SKU-77 extra large (box, 10) |
| Vinyl gloves, powder-free | SKU-1 small, SKU-2 medium, SKU-3 large, SKU-4 extra large (box, 10) |
| Latex gloves, powder-free | SKU-78 small, SKU-79 medium, SKU-80 large (box, 10) |
| Packing tape, 48 mm x 100 m | SKU-84 clear, SKU-85 brown (roll, 36) |
| Masking tape | SKU-86 24 mm x 50 m (roll, 48), SKU-87 48 mm x 50 m (roll, 24) |
| Hex nuts, zinc | SKU-131 M6, SKU-132 M8, SKU-133 M10, SKU-22 M12 (box of 100, 10) |
| Nylon lock nuts, zinc | SKU-23 M6, SKU-24 M8, SKU-25 M10 (box of 100, 10) |
| Flat washers, zinc | SKU-134 M6, SKU-135 M8, SKU-136 M10 (box of 100, 10) |
| Machine bolts, hex, zinc | SKU-128 M6 x 30, SKU-129 M8 x 40, SKU-130 M10 x 50, SKU-21 M12 x 60 (box of 50, 10) |
| Wood screws, zinc, countersunk | SKU-17 3.5 x 25, SKU-124 4 x 30, SKU-125 4 x 40, SKU-126 5 x 50, SKU-127 5 x 70, SKU-18 6 x 80 mm (box of 200, 10) |
| High-visibility vest | SKU-37/38/39 orange M/L/XL, SKU-160/161/162 yellow M/L/XL (each, 10) |
| Safety boots, steel toe | SKU-41 size 8, SKU-42 size 9, SKU-43 size 10, SKU-44 size 11 (pair, 1) |
| Storage bin, stackable | red SKU-59/60/61, yellow SKU-62/63/64, blue SKU-184/185/186, small/medium/large (each, 10) |
| Toner cartridge, laser | SKU-190 black, SKU-65 cyan, SKU-66 magenta, SKU-67 yellow (each, 2) |
| Shipping box | single wall SKU-7 200x150x100, SKU-94 300x200x150, SKU-95 400x300x200, SKU-96 500x400x300, SKU-97 600x400x400, SKU-8 700x500x500 (each, 25); double wall SKU-98 400x300x300, SKU-99 600x400x400 (each, 15) |
| Alkaline batteries / rechargeable NiMH | SKU-115 AA, SKU-116 AAA (pack of 4, 12); SKU-14 AA, SKU-15 AAA (pack of 4, 10) |
| Lithium coin cell | SKU-16 CR2025, SKU-118 CR2032 (each, 20) |
| LED bulb | SKU-55 GU10 5 W warm, SKU-176 E27 9 W warm, SKU-177 E27 9 W cool (each, 10) |
| Drinking water, 500 ml | SKU-195 still, SKU-71 sparkling (bottle, 24) |
| Safety glasses | SKU-157 clear lens, SKU-158 tinted lens (pair, 12) |

## 2. Ambiguous units

A unit that could mean what a site counts or the supplier's case. For example "4 box" of an item a
site counts as "box of 100" (is it 4 boxes or 4 cases of boxes?), "1 carton", "1 pk", "1 roll" of
something counted per roll of 50.

| Item | Unit, case size |
|---|---|
| SKU-131 Hex nuts, zinc, M6 | box of 100, 10 |
| SKU-17 Wood screws, 3.5 x 25 mm | box of 200, 10 |
| SKU-10 Document enclosure wallets, A5 | box of 1000, 1 |
| SKU-49 Envelopes, C5, white, self-seal | box of 500, 1 |
| SKU-165 Ballpoint pens, blue | box of 50, 10 |
| SKU-167 Permanent markers, black, bullet tip | box of 12, 10 |
| SKU-119 Cable ties, black, nylon, 100 mm | pack of 100, 10 |
| SKU-69 Paper cups, 12 oz | pack of 50, 20 |
| SKU-152 Microfibre cloths, blue | pack of 10, 10 |
| SKU-142 Bin liners, black, 30 L | roll of 50, 10 |
| SKU-28 Bin liners, black, heavy duty, 120 L | roll of 25, 10 |
| SKU-113 Copy paper, A4, 80 gsm | ream, 5 |
| SKU-75 Nitrile gloves, medium | box, 10 |

If you think a line is truly ambiguous, a person would have to check it: write `none` only if no SKU
fits. If the SKU is clear but the quantity isn't, still give the quantity you'd book. The eval only
needs intake to send that line to review, not to agree with you.

## 3. A number inside the description

Numbers that belong to the item, not the count: sizes, lengths, wattages, "pack of 4", "2-ply".

| Item | Unit, case size |
|---|---|
| SKU-84 Packing tape, clear, 48 mm x 100 m | roll, 36 |
| SKU-89 Floor marking tape, 50 mm x 33 m, yellow | roll, 12 |
| SKU-111 Thermal receipt paper, 80 mm x 80 m | roll, 20 |
| SKU-112 Thermal receipt paper, 57 mm x 40 m | roll, 50 |
| SKU-12 Shipping labels, thermal, 100 x 100 mm | roll, 12 |
| SKU-108 Shipping labels, thermal, 100 x 150 mm | roll, 12 |
| SKU-54 LED tube, T8, 1500 mm, 22 W | each, 10 |
| SKU-175 LED tube, T8, 1200 mm, 18 W | each, 10 |
| SKU-57 Extension lead, 6 socket, 3 m | each, 6 |
| SKU-178 Extension lead, 4 socket, 2 m | each, 6 |
| SKU-5 Chemical-resistant gloves, nitrile, 330 mm, medium | pair, 12 |
| SKU-14 Rechargeable batteries, NiMH, AA | pack of 4, 10 |
| SKU-103 Zip-lock bags, 4 mil, 100 x 150 mm | pack of 100, 10 |

## 4. A total line that looks like an item

Lines a careless reader would take as goods: "Total items: 12", "12 cartons total", "Boxes on
pallet: 3", "Back-ordered: 2 x ...". These aren't expected lines (or, for a back-order, aren't
received), so leave them out of `expected`. Put them in documents that also have real items.

## When you're done

Tell Claude. It converts and checks the cases, then asks before the paid runs (about $1 per
implementation).

The full catalog is [`../seed/catalog.json`](../seed/catalog.json).
