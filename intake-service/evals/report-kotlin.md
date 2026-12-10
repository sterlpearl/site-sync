# Intake eval report

- Implementation: kotlin
- Date: 2026-12-10T22:14:23.724Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 80 (80 generated, 0 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 320 lines) |
| Match precision | 100.0% (of 265 READY automatically) |
| Coverage | 96.0% |
| Review rate | 17.2% |
| Lines found | 100.0% (320 of 320; 0 missed, 0 extra) |
| Count accuracy | 99.7% (of 320) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0123 (run total $0.98) |
| Latency per document | mean 5.5s, p95 8.4s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 14.4% | 0.0% | 99.3% |
| 0.55 | 14.4% | 0.0% | 99.3% |
| 0.60 | 14.4% | 0.0% | 99.3% |
| 0.65 | 14.4% | 0.0% | 99.3% |
| 0.70 | 14.4% | 0.0% | 99.3% |
| 0.75 | 14.4% | 0.0% | 99.3% |
| 0.80 | 14.4% | 0.0% | 99.3% |
| 0.85 | 15.6% | 0.0% | 97.8% |
| 0.90 | 17.2% | 0.0% | 96.0% |
| 0.95 | 28.4% | 0.0% | 83.0% |

Recommended threshold: **0.80**, the lowest review rate with false accepts under 1%.

## Gates

Passed.

Coverage gate skipped: no baseline for this implementation yet.
