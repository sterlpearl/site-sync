# Mapping the 100 new cases (hand-021 to hand-120) to the catalog

Your cases answer each line with your item code and a quantity in its base unit (each, roll or pair),
for example `BAT-ALK-AA -> 96 EA`. The golden set needs our catalog SKU and a quantity in that SKU's
unit. That's the only thing missing. You decide it once per item code, in
[`hand-cases-mapping.txt`](hand-cases-mapping.txt). Then Claude converts all 100 cases from your
decisions and checks them. Your documents and your "do not receive" answers stay as they are.

## What to write for each item code

In `hand-cases-mapping.txt`, complete each line with one of these:

| Write | When | Example |
|---|---|---|
| `=> SKU-NN` | The item is that catalog item. The count converts by itself, because the catalog unit says how many it holds ("pack of 4", "box of 100", "roll of 50") or it's the same unit as yours (each, pair, roll). | `BAT-ALK-AA => SKU-115` (96 each = 24 packs of 4) |
| `=> SKU-NN, N per <unit>` | The catalog unit doesn't say how many of your units it holds: a bare "box" (the nitrile gloves, SKU-74 to 77), or pairs when your lines count single gloves (SKU-6). Say how many of your units one catalog unit holds. The notes below mark each case. | `GLV-NIT-L-100 => SKU-76, 100 per box` |
| `=> none` | No catalog item is this item. Those lines become "no match": intake should send them to a person. | `BAT-ALK-D => none` |
| `=> same as CODE` | Only for the 12 packed variants (`-PK24`, `-BX12`, `-CS6`...), if they're the same item as their base code. Your answers for them are already in base units, so nothing else is needed. | `BAT-ALK-AA-PK24 => same as BAT-ALK-AA` |

**How close is close enough?** That's your call, and it's the point of the exercise. A rule of thumb:
would a receiving clerk book this delivery against that SKU, or call the supplier? If the size,
thread, material or colour differs in a way that matters on the shelf, it's `none`. The "nearest"
items below are what the catalog has of the same kind, with how they differ. They're there so you
don't have to search the catalog, not as suggestions.

## What happens after

- Claude converts every expected line: your quantity divided by how many of your units the catalog
  unit holds. If a line doesn't come out whole (for example 50 each against a box of 100), it isn't
  guessed. It's listed for you to decide: change the line's quantity, make it `none`, or drop the line.
  The notes below say, for each nearest item, whether all lines come out whole.
- "Do not receive" lines stay out of the expected lines, as in hand-017 to hand-020.
- If most items end up `none`, these become mostly no-match cases. That's still a useful test, but a
  different one from near-duplicates. Changing the documents to items we stock, or adding items to
  the catalog, are other options. Adding to the catalog changes every generated case too (`npm run golden`), so it's a bigger change.
- Then the validation as before, and a paid eval run only after you say so.

## The item codes

The base unit is what your answers count in. "Lines" is how many expected lines use the code. The "come out whole" counts include the code's packed variants, if it has any, since they'd usually map the same way.

### Batteries
- **`BAT-ALK-AA`**: INDUSTRIAL ALKALINE BATTERY AA 1.5V. 28 lines, in each (24 to 144).
  - nearest: SKU-115 Alkaline batteries, AA. catalog unit: pack of 4; all 37 lines come out whole.
  - nearest: SKU-14 Rechargeable batteries, NiMH, AA (rechargeable NiMH, not alkaline). catalog unit: pack of 4; all 37 lines come out whole.
- **`BAT-ALK-AA-PK24`**: INDUSTRIAL ALKALINE BATTERY AA 1.5V. 9 lines, in each. Packed variant of `BAT-ALK-AA`.
- **`BAT-ALK-AAA`**: INDUSTRIAL ALKALINE BATTERY AAA 1.5V. 29 lines, in each (24 to 96).
  - nearest: SKU-116 Alkaline batteries, AAA. catalog unit: pack of 4; all 36 lines come out whole.
  - nearest: SKU-15 Rechargeable batteries, NiMH, AAA (rechargeable NiMH, not alkaline). catalog unit: pack of 4; all 36 lines come out whole.
- **`BAT-ALK-AAA-BX12`**: INDUSTRIAL ALKALINE BATTERY AAA 1.5V. 7 lines, in each. Packed variant of `BAT-ALK-AAA`.
- **`BAT-ALK-D`**: INDUSTRIAL ALKALINE BATTERY D CELL. 35 lines, in each (12 to 48).
  - nearest: SKU-115 Alkaline batteries, AA (AA, not D: the catalog has no D cells). catalog unit: pack of 4; all 35 lines come out whole.
  - nearest: SKU-116 Alkaline batteries, AAA (AAA, not D). catalog unit: pack of 4; all 35 lines come out whole.
- **`BAT-LTH-9V`**: LITHIUM 9V BATTERY HIGH CAPACITY. 29 lines, in each (12 to 36).
  - nearest: SKU-117 Alkaline battery, 9 V (alkaline, not lithium). catalog unit: each; all 29 lines come out whole.
- **`BAT-LTH-AA-15V`**: LITHIUM PRIMARY BATTERY AA 1.5V NON-RECHARGEABLE. 3 lines, in each (48 to 48).
  - nearest: SKU-115 Alkaline batteries, AA (alkaline, not lithium). catalog unit: pack of 4; all 3 lines come out whole.
  - nearest: SKU-14 Rechargeable batteries, NiMH, AA (rechargeable NiMH, not lithium). catalog unit: pack of 4; all 3 lines come out whole.
- **`BAT-NCR-AA-12V`**: NIMH RECHARGEABLE BATTERY AA 1.2V 2400MAH. 9 lines, in each (48 to 48).
  - nearest: SKU-14 Rechargeable batteries, NiMH, AA (no capacity stated in the catalog). catalog unit: pack of 4; all 9 lines come out whole.

### Bolts
- **`BLT-CAR-516X15`**: CARRIAGE BOLT 5/16-18 X 1-1/2IN GALV. 27 lines, in each (100 to 200).
  - nearest: SKU-128 Machine bolts, hex, zinc, M6 x 30 (hex machine bolt M6 x 30, not a 5/16 carriage bolt). catalog unit: box of 50; all 27 lines come out whole.
  - nearest: SKU-129 Machine bolts, hex, zinc, M8 x 40 (hex machine bolt M8 x 40). catalog unit: box of 50; all 27 lines come out whole.
- **`BLT-HEX-3816X2`**: HEX HEAD BOLT 3/8-16 X 2IN GRADE 5 ZINC. 34 lines, in each (50 to 250).
  - nearest: SKU-129 Machine bolts, hex, zinc, M8 x 40 (M8 x 40 (3/8 in is about 9.5 mm; 2 in is about 51 mm)). catalog unit: box of 50; all 34 lines come out whole.
  - nearest: SKU-130 Machine bolts, hex, zinc, M10 x 50 (M10 x 50). catalog unit: box of 50; all 34 lines come out whole.
- **`BLT-HEX-3824X2`**: HEX HEAD BOLT 3/8-24 UNF X 2IN GRADE 8. 6 lines, in each (100 to 100).
  - nearest: SKU-129 Machine bolts, hex, zinc, M8 x 40 (M8 x 40, no thread pitch stated). catalog unit: box of 50; all 6 lines come out whole.
  - nearest: SKU-130 Machine bolts, hex, zinc, M10 x 50 (M10 x 50). catalog unit: box of 50; all 6 lines come out whole.
- **`BLT-HEX-M8X30`**: HEX CAP SCREW BOLT M8-1.25 X 30MM GR8.8. 25 lines, in each (100 to 500).
  - nearest: SKU-129 Machine bolts, hex, zinc, M8 x 40 (M8 x 40, not x 30). catalog unit: box of 50; all 31 lines come out whole.
  - nearest: SKU-128 Machine bolts, hex, zinc, M6 x 30 (M6 x 30). catalog unit: box of 50; all 31 lines come out whole.
- **`BLT-HEX-M8X30-C`**: HEX CAP SCREW BOLT M8-1.25 X 30MM GR8.8. 6 lines, in each. Packed variant of `BLT-HEX-M8X30`.
- **`BLT-HEX-M8X35-LH`**: HEX CAP SCREW BOLT M8-1.25 X 35MM. 7 lines, in each (100 to 100).
  - nearest: SKU-129 Machine bolts, hex, zinc, M8 x 40 (M8 x 40, not x 35; no left-hand thread). catalog unit: box of 50; all 7 lines come out whole.

### Boots
- **`BOT-CMP-11W`**: COMPOSITE TOE SAFETY BOOTS SZ 11W. 31 lines, in pair (2 to 5).
  - nearest: SKU-44 Safety boots, steel toe, size 11 (steel toe, not composite; no width stated). catalog unit: pair; all 31 lines come out whole.
- **`BOT-PVC-09`**: PVC KNEE BOOT SLIP RESISTANT SZ 9. 27 lines, in pair (4 to 8).
  - nearest: SKU-42 Safety boots, steel toe, size 9 (steel-toe safety boot, not a PVC knee boot). catalog unit: pair; all 27 lines come out whole.
- **`BOT-STL-105EE`**: STEEL TOE WORK BOOT SZ 10.5 EE EXTRA WIDE. 7 lines, in pair (3 to 3).
  - nearest: SKU-43 Safety boots, steel toe, size 10 (size 10, not 10.5 EE). catalog unit: pair; all 7 lines come out whole.
  - nearest: SKU-44 Safety boots, steel toe, size 11 (size 11). catalog unit: pair; all 7 lines come out whole.
- **`BOT-STL-10M`**: STEEL TOE WORK BOOTS WATERPROOF SZ 10M. 29 lines, in pair (2 to 6).
  - nearest: SKU-43 Safety boots, steel toe, size 10 (not stated as waterproof). catalog unit: pair; all 41 lines come out whole.
- **`BOT-STL-10M-CS6`**: STEEL TOE WORK BOOTS WATERPROOF SZ 10M. 12 lines, in pair. Packed variant of `BOT-STL-10M`.

### Gloves
- **`GLV-CUT5-L-PR`**: ANSI A5 CUT RESISTANT GLOVES LARGE. 17 lines, in pair (10 to 20).
  - nearest: SKU-82 Cut-resistant work gloves, large (no ANSI level stated). catalog unit: pair; all 17 lines come out whole.
- **`GLV-LTH-L-DZ`**: LEATHER PALM WORK GLOVES LARGE. 9 lines, in pair (36 to 36).
  - nearest: SKU-82 Cut-resistant work gloves, large (cut-resistant, not leather: the catalog has no leather gloves). catalog unit: pair; all 9 lines come out whole.
- **`GLV-LTH-M-PR`**: LEATHER WORK GLOVES COWHIDE MEDIUM. 21 lines, in pair (6 to 24).
  - nearest: SKU-81 Cut-resistant work gloves, medium (cut-resistant, not leather). catalog unit: pair; all 21 lines come out whole.
- **`GLV-NIT-L-100`**: NITRILE EXAM GLOVES POWDER FREE LARGE. 22 lines, in each (100 to 500).
  - nearest: SKU-76 Nitrile gloves, powder-free, large. catalog unit: box; a bare box: needs `N per box`.
- **`GLV-NIT-L-3MIL`**: NITRILE GLOVES LARGE BLUE (3.0 MIL LIGHT DUTY). 7 lines, in each (500 to 500).
  - nearest: SKU-76 Nitrile gloves, powder-free, large (no thickness or colour stated). catalog unit: box; a bare box: needs `N per box`.
- **`GLV-NIT-L-8MIL-BLK`**: NITRILE GLOVES LARGE BLACK (8.0 MIL HD). 12 lines, in each (300 to 300).
  - nearest: SKU-76 Nitrile gloves, powder-free, large (no thickness or colour stated). catalog unit: box; a bare box: needs `N per box`.
  - nearest: SKU-6 Chemical-resistant gloves, nitrile, 330 mm, large (chemical-resistant, 330 mm). catalog unit: pair, but your lines count single gloves: needs `N per pair`.
- **`GLV-NIT-L-BX100`**: NITRILE EXAM GLOVES LARGE POWDER FREE. 5 lines, in each. Packed variant of `GLV-NIT-L-100`.
- **`GLV-NIT-XL-100`**: NITRILE EXAM GLOVES POWDER FREE X-LARGE. 32 lines, in each (100 to 400).
  - nearest: SKU-77 Nitrile gloves, powder-free, extra large. catalog unit: box; a bare box: needs `N per box`.

### Liners
- **`LNR-13G-09MIL`**: TALL KITCHEN BIN LINER 13 GAL 0.9 MIL. 27 lines, in each (200 to 400).
  - nearest: SKU-142 Bin liners, black, 30 L (30 L (13 gal is about 49 L)). catalog unit: roll of 50; all 27 lines come out whole.
  - nearest: SKU-143 Bin liners, black, 60 L (60 L). catalog unit: roll of 50; all 27 lines come out whole.
- **`LNR-33G-15MIL`**: CAN LINER TRASH BAG 33 GAL 1.5 MIL CLEAR. 31 lines, in each (100 to 500).
  - nearest: SKU-144 Bin liners, black, 120 L (black 120 L (33 gal is about 125 L), not clear). catalog unit: roll of 50; all 40 lines come out whole.
  - nearest: SKU-145 Bin liners, clear, recycling, 60 L (clear recycling, 60 L). catalog unit: roll of 50; all 40 lines come out whole.
- **`LNR-33G-15MIL-CS250`**: CAN LINER TRASH BAG 33 GAL 1.5 MIL. 9 lines, in each. Packed variant of `LNR-33G-15MIL`.
- **`LNR-55G-12MIL-CLR`**: DRUM LINER 55 GAL CLEAR 1.2 MIL LIGHT. 10 lines, in each (100 to 100).
  - nearest: SKU-29 Bin liners, black, heavy duty, 240 L (black heavy duty 240 L (55 gal is about 208 L), not clear). catalog unit: roll of 25; all 10 lines come out whole.
- **`LNR-55G-3MIL`**: HEAVY DUTY DRUM LINER 55 GAL 3.0 MIL BLACK. 30 lines, in each (50 to 200).
  - nearest: SKU-29 Bin liners, black, heavy duty, 240 L (heavy duty 240 L (55 gal is about 208 L)). catalog unit: roll of 25; all 39 lines come out whole.
- **`LNR-55G-3MIL-RL50`**: HEAVY DUTY DRUM LINER 55 GAL 3.0 MIL. 9 lines, in each. Packed variant of `LNR-55G-3MIL`.

### Nuts
- **`NUT-FLG-M10-150`**: SERRATED FLANGE NUT M10-1.50 CLASS 8. 31 lines, in each (50 to 200).
  - nearest: SKU-133 Hex nuts, zinc, M10 (plain hex nut, not serrated flange). catalog unit: box of 100; 10 of 31 lines don't come out whole (50 each).
  - nearest: SKU-25 Nylon lock nuts, zinc, M10 (nylon lock nut M10). catalog unit: box of 100; 10 of 31 lines don't come out whole (50 each).
- **`NUT-HEX-M8-100F`**: HEX NUT ZINC STEEL M8-1.00 FINE PITCH. 9 lines, in each (200 to 200).
  - nearest: SKU-132 Hex nuts, zinc, M8 (no thread pitch stated (fine 1.00 vs standard 1.25)). catalog unit: box of 100; all 9 lines come out whole.
- **`NUT-HEX-M8-125`**: HEX NUT ZINC PLATED STEEL M8-1.25. 29 lines, in each (100 to 500).
  - nearest: SKU-132 Hex nuts, zinc, M8. catalog unit: box of 100; 6 of 38 lines don't come out whole (250 each).
- **`NUT-HEX-M8-125-C`**: HEX NUT ZINC PLATED STEEL M8-1.25. 9 lines, in each. Packed variant of `NUT-HEX-M8-125`.
- **`NUT-NYL-1420`**: NYLON INSERT LOCK NUT 1/4-20 SS304. 31 lines, in each (100 to 500).
  - nearest: SKU-23 Nylon lock nuts, zinc, M6 (M6, zinc (1/4 in is about 6.35 mm; yours is stainless 304)). catalog unit: box of 100; all 31 lines come out whole.

### Screws
- **`SCR-MC-M4X12`**: MACHINE SCREW FLAT HEAD M4-0.7 X 12MM. 28 lines, in each (100 to 500).
  - nearest: SKU-19 Self-tapping screws, pan head, zinc, 4.2 x 13 mm (self-tapping pan head 4.2 x 13, not a flat-head machine screw). catalog unit: box of 200; 28 of 28 lines don't come out whole (100, 500 each).
- **`SCR-SHT-8X34`**: SHEET METAL SCREW PHILLIPS PAN #8 X 3/4IN. 27 lines, in each (200 to 1000).
  - nearest: SKU-20 Self-tapping screws, pan head, zinc, 4.8 x 19 mm (4.8 x 19 (#8 is about 4.2 mm; 3/4 in is about 19 mm)). catalog unit: box of 200; 8 of 34 lines don't come out whole (500 each).
  - nearest: SKU-19 Self-tapping screws, pan head, zinc, 4.2 x 13 mm (4.2 x 13). catalog unit: box of 200; 8 of 34 lines don't come out whole (500 each).
- **`SCR-SHT-8X34-M`**: SHEET METAL SCREW PHILLIPS PAN #8 X 3/4IN. 7 lines, in each. Packed variant of `SCR-SHT-8X34`.
- **`SCR-SHT-8X34-SS316`**: SHEET METAL SCREW #8 X 3/4IN 316 MARINE SS. 5 lines, in each (250 to 250).
  - nearest: SKU-20 Self-tapping screws, pan head, zinc, 4.8 x 19 mm (zinc, not 316 stainless). catalog unit: box of 200; 5 of 5 lines don't come out whole (250 each).
  - nearest: SKU-19 Self-tapping screws, pan head, zinc, 4.2 x 13 mm (4.2 x 13, zinc). catalog unit: box of 200; 5 of 5 lines don't come out whole (250 each).
- **`SCR-WOD-10X25`**: WOOD SCREW COARSE THREAD #10 X 2-1/2IN. 23 lines, in each (250 to 500).
  - nearest: SKU-126 Wood screws, zinc, countersunk, 5 x 50 mm (5 x 50 (#10 is about 4.8 mm; 2-1/2 in is about 64 mm)). catalog unit: box of 200; 23 of 26 lines don't come out whole (250, 500 each).
  - nearest: SKU-127 Wood screws, zinc, countersunk, 5 x 70 mm (5 x 70). catalog unit: box of 200; 23 of 26 lines don't come out whole (250, 500 each).
- **`SCR-WOD-10X25-BX250`**: WOOD SCREW COARSE THREAD #10 X 2-1/2IN. 3 lines, in each. Packed variant of `SCR-WOD-10X25`.

### Tape
- **`TPE-DUC-2X60-NUC`**: NUCLEAR GRADE DUCT TAPE 2IN X 60YD RED. 14 lines, in roll (12 to 12).
  - nearest: SKU-88 Duct tape, silver, 48 mm x 25 m (silver 48 mm x 25 m (yours: red, 60 yd is about 55 m)). catalog unit: roll; all 14 lines come out whole.
- **`TPE-DUC-2X60-SLV`**: HEAVY DUTY DUCT TAPE SILVER 2IN X 60YD. 21 lines, in roll (12 to 48).
  - nearest: SKU-88 Duct tape, silver, 48 mm x 25 m (48 mm x 25 m (60 yd is about 55 m)). catalog unit: roll; all 21 lines come out whole.
- **`TPE-ELEC-34X66`**: VINYL ELECTRICAL TAPE BLACK 3/4IN X 66FT. 26 lines, in roll (10 to 50).
  - nearest: SKU-201 Electrical tape, PVC, 19 mm x 20 m, black (19 mm x 20 m: the same size in metric). catalog unit: roll; all 33 lines come out whole.
- **`TPE-ELEC-34X66-SLV10`**: VINYL ELECTRICAL TAPE BLACK 3/4IN X 66FT. 7 lines, in roll. Packed variant of `TPE-ELEC-34X66`.
- **`TPE-MSK-1X60`**: PAINTERS MASKING TAPE BLUE 1IN X 60YD. 21 lines, in roll (18 to 36).
  - nearest: SKU-86 Masking tape, 24 mm x 50 m (24 mm x 50 m (60 yd is about 55 m); not stated as blue or painters). catalog unit: roll; all 21 lines come out whole.
- **`TPE-PCK-2X110`**: CLEAR CARTON SEALING TAPE 2IN X 110YD. 29 lines, in roll (36 to 144).
  - nearest: SKU-84 Packing tape, clear, 48 mm x 100 m (48 mm x 100 m: the same size in metric). catalog unit: roll; all 37 lines come out whole.
- **`TPE-PCK-2X110-CS36`**: CLEAR CARTON SEALING TAPE 2IN X 110YD. 8 lines, in roll. Packed variant of `TPE-PCK-2X110`.
- **`TPE-PCK-3X110-ACR`**: CARTON SEALING TAPE 3IN X 110YD ACRYLIC. 11 lines, in roll (36 to 36).
  - nearest: SKU-84 Packing tape, clear, 48 mm x 100 m (48 mm wide, not 72 mm (3 in)). catalog unit: roll; all 11 lines come out whole.
