# Intake eval report

- Implementation: typescript
- Date: 2026-12-11T23:00:01.731Z
- Model: claude-sonnet-5-5
- Prompt version: extract-v2+match-v1
- Cases: 125 (80 generated, 45 hand-written)
- Threshold: 0.9

## Metrics

| Metric | Value |
|---|---|
| **False-accept rate** | **0.0%** (0 of 629 lines) |
| Match precision | 100.0% (of 326 READY automatically) |
| Coverage | 70.6% |
| Review rate | 48.2% |
| Lines found | 100.0% (626 of 626; 0 missed, 3 extra) |
| Count accuracy | 99.7% (of 371) |
| Unit accuracy | 99.7% |
| Pack size accuracy | 100.0% |
| Cost per document | $0.0160 (run total $2.00) |
| Latency per document | mean 7.7s, p95 12.1s |

## Threshold sweep

| Threshold | Review rate | False-accept rate | Coverage |
|---|---|---|---|
| 0.50 | 41.8% | 0.0% | 79.2% |
| 0.55 | 41.8% | 0.0% | 79.2% |
| 0.60 | 41.8% | 0.0% | 79.2% |
| 0.65 | 43.4% | 0.0% | 77.1% |
| 0.70 | 43.4% | 0.0% | 77.1% |
| 0.75 | 43.4% | 0.0% | 77.1% |
| 0.80 | 43.4% | 0.0% | 77.1% |
| 0.85 | 46.7% | 0.0% | 72.5% |
| 0.90 | 48.2% | 0.0% | 70.6% |
| 0.95 | 58.7% | 0.0% | 56.3% |

Recommended threshold: **0.60**, the lowest review rate with false accepts under 1%.

## Gates

- FAILED: coverage 70.6% is more than 3 points below the baseline's 93.7%
