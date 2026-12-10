# Intake eval report

- Implementation: typescript
- Date: 2026-12-10T12:57:39.364Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 80 (80 generated, 0 hand-written)
- Threshold: 0.95

> This run was graded at the old default, 0.95. The default is now 0.90 (SPEC 8, M8.5), and `baseline-typescript.json` records the 0.90 row of the sweep below: coverage 95.7%, review rate 17.5%, no false accepts.

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 320 lines) |
| Match precision | 100.0% (of 230 READY automatically) |
| Coverage | 83.3% |
| Review rate | 28.1% |
| Lines found | 100.0% (320 of 320; 0 missed, 0 extra) |
| Count accuracy | 99.7% (of 320) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0123 (run total $0.98) |
| Latency per document | mean 4.9s, p95 7.6s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 14.4% | 0.0% | 99.3% |
| 0.55 | 14.4% | 0.0% | 99.3% |
| 0.60 | 14.7% | 0.0% | 98.9% |
| 0.65 | 14.7% | 0.0% | 98.9% |
| 0.70 | 14.7% | 0.0% | 98.9% |
| 0.75 | 14.7% | 0.0% | 98.9% |
| 0.80 | 14.7% | 0.0% | 98.9% |
| 0.85 | 15.6% | 0.0% | 97.8% |
| 0.90 | 17.5% | 0.0% | 95.7% |
| 0.95 | 28.1% | 0.0% | 83.3% |

Recommended threshold: **0.55**, the lowest review rate with false accepts under 1%.

## Gates

Passed.

Coverage gate skipped: no baseline.json yet.
