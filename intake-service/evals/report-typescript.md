# Intake eval report

- Implementation: typescript
- Date: 2026-12-31T14:25:13.999Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 125 (80 generated, 45 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 627 lines) |
| Match precision | 100.0% (of 322 READY automatically) |
| Coverage | 69.7% |
| Review rate | 48.6% |
| Lines found | 100.0% (626 of 626; 0 missed, 1 extra) |
| Count accuracy | 99.7% (of 371) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0160 (run total $2.00) |
| Latency per document | mean 5.5s, p95 8.7s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 41.5% | 0.0% | 79.4% |
| 0.55 | 41.5% | 0.0% | 79.4% |
| 0.60 | 41.5% | 0.0% | 79.4% |
| 0.65 | 42.9% | 0.0% | 77.5% |
| 0.70 | 42.9% | 0.0% | 77.5% |
| 0.75 | 43.2% | 0.0% | 77.1% |
| 0.80 | 43.2% | 0.0% | 77.1% |
| 0.85 | 46.4% | 0.0% | 72.7% |
| 0.90 | 48.6% | 0.0% | 69.7% |
| 0.95 | 58.5% | 0.0% | 56.3% |

Recommended threshold: **0.60**, the lowest review rate with false accepts under 1%.

## Gates

Passed.
