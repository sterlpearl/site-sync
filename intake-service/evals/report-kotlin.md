# Intake eval report

- Implementation: kotlin
- Date: 2026-12-11T23:03:51.050Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 125 (80 generated, 45 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 629 lines) |
| Match precision | 100.0% (of 322 READY automatically) |
| Coverage | 69.7% |
| Review rate | 48.8% |
| Lines found | 100.0% (626 of 626; 0 missed, 3 extra) |
| Count accuracy | 99.7% (of 371) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0160 (run total $1.99) |
| Latency per document | mean 6.9s, p95 11.0s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 41.8% | 0.0% | 79.2% |
| 0.55 | 41.8% | 0.0% | 79.2% |
| 0.60 | 41.8% | 0.0% | 79.2% |
| 0.65 | 43.4% | 0.0% | 77.1% |
| 0.70 | 43.4% | 0.0% | 77.1% |
| 0.75 | 43.6% | 0.0% | 76.8% |
| 0.80 | 43.6% | 0.0% | 76.8% |
| 0.85 | 46.7% | 0.0% | 72.5% |
| 0.90 | 48.8% | 0.0% | 69.7% |
| 0.95 | 58.5% | 0.0% | 56.5% |

Recommended threshold: **0.60**, the lowest review rate with false accepts under 1%.

## Gates

- FAILED: coverage 69.7% is more than 3 points below the baseline's 94.3%
