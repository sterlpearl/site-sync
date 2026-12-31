# Intake eval report

- Implementation: kotlin
- Date: 2026-12-31T14:27:59.542Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 125 (80 generated, 45 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 627 lines) |
| Match precision | 100.0% (of 325 READY automatically) |
| Coverage | 70.3% |
| Review rate | 48.2% |
| Lines found | 100.0% (626 of 626; 0 missed, 1 extra) |
| Count accuracy | 99.7% (of 371) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0160 (run total $2.00) |
| Latency per document | mean 5.0s, p95 8.4s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 41.5% | 0.0% | 79.4% |
| 0.55 | 41.5% | 0.0% | 79.4% |
| 0.60 | 41.5% | 0.0% | 79.4% |
| 0.65 | 43.1% | 0.0% | 77.3% |
| 0.70 | 43.1% | 0.0% | 77.3% |
| 0.75 | 43.2% | 0.0% | 77.1% |
| 0.80 | 43.4% | 0.0% | 76.8% |
| 0.85 | 46.6% | 0.0% | 72.5% |
| 0.90 | 48.2% | 0.0% | 70.3% |
| 0.95 | 58.1% | 0.0% | 56.9% |

Recommended threshold: **0.60**, the lowest review rate with false accepts under 1%.

## Gates

Passed.
