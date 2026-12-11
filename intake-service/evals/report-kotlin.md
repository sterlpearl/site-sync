# Intake eval report

- Implementation: kotlin
- Date: 2026-12-11T08:02:02.432Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 100 (80 generated, 20 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 378 lines) |
| Match precision | 100.0% (of 315 READY automatically) |
| Coverage | 94.3% |
| Review rate | 16.7% |
| Lines found | 100.0% (378 of 378; 0 missed, 0 extra) |
| Count accuracy | 99.7% (of 371) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0117 (run total $1.17) |
| Latency per document | mean 4.8s, p95 7.7s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 14.3% | 0.0% | 97.0% |
| 0.55 | 14.3% | 0.0% | 97.0% |
| 0.60 | 14.3% | 0.0% | 97.0% |
| 0.65 | 14.3% | 0.0% | 97.0% |
| 0.70 | 14.3% | 0.0% | 97.0% |
| 0.75 | 14.3% | 0.0% | 97.0% |
| 0.80 | 14.3% | 0.0% | 97.0% |
| 0.85 | 15.1% | 0.0% | 96.1% |
| 0.90 | 16.7% | 0.0% | 94.3% |
| 0.95 | 31.2% | 0.0% | 77.8% |

Recommended threshold: **0.80**, the lowest review rate with false accepts under 1%.

## Gates

Passed.
