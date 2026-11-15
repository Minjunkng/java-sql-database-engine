# M1 report — measured local synthetic data

These are reproducible local experiments, not the missing instructor traces.

The overview describes three published traces plus two hidden traces; M1 describes five published plus two hidden. No instructor trace files were attached. The five inputs and policy tables below are explicitly synthetic, with saved files and SHA-256 hashes in `measurements/synthetic_traces/` and `measurements/trace_provenance.json`. Official trace results remain pending. Run only the actual instructor files available to you using `tools/run_traces.py`; do not fill missing official results with generated tests. See `TRACE_STATUS.txt`.

Run `make benchmark` to reproduce. Java I/O counters count physical disk-manager calls.

## Page capacity

| Schema | Record bytes | Computed records/page | Measured |
| --- | --- | --- | --- |
| Ints | 12 | 255 | 255 |
| Short | 13 | 240 | 240 |
| Long | 206 | 19 | 19 |

All three capacities agree. INTs uses 12-byte records; Short uses the specified 13-byte `(42,bob,7)` encoding; Long uses a full 200-byte VARCHAR. A declared VARCHAR maximum alone does not determine capacity unless actual byte lengths are also given.

## Replacement policies

### LRU

| Synthetic trace | B | Hits | Misses | Hit rate |
| --- | --- | --- | --- | --- |
| cycle6 | 4 | 0 | 1200 | 0.0000 |
| cycle6 | 16 | 1194 | 6 | 0.9950 |
| cycle6 | 64 | 1194 | 6 | 0.9950 |
| cycle6 | 256 | 1194 | 6 | 0.9950 |
| hotset | 4 | 250 | 950 | 0.2083 |
| hotset | 16 | 877 | 323 | 0.7308 |
| hotset | 64 | 1085 | 115 | 0.9042 |
| hotset | 256 | 1092 | 108 | 0.9100 |
| sequential80x10 | 4 | 0 | 800 | 0.0000 |
| sequential80x10 | 16 | 0 | 800 | 0.0000 |
| sequential80x10 | 64 | 0 | 800 | 0.0000 |
| sequential80x10 | 256 | 720 | 80 | 0.9000 |
| uniform200 | 4 | 20 | 1180 | 0.0167 |
| uniform200 | 16 | 84 | 1116 | 0.0700 |
| uniform200 | 64 | 368 | 832 | 0.3067 |
| uniform200 | 256 | 1000 | 200 | 0.8333 |
| alternating | 4 | 0 | 1200 | 0.0000 |
| alternating | 16 | 0 | 1200 | 0.0000 |
| alternating | 64 | 1150 | 50 | 0.9583 |
| alternating | 256 | 1150 | 50 | 0.9583 |

### CLOCK

| Synthetic trace | B | Hits | Misses | Hit rate |
| --- | --- | --- | --- | --- |
| cycle6 | 4 | 0 | 1200 | 0.0000 |
| cycle6 | 16 | 1194 | 6 | 0.9950 |
| cycle6 | 64 | 1194 | 6 | 0.9950 |
| cycle6 | 256 | 1194 | 6 | 0.9950 |
| hotset | 4 | 240 | 960 | 0.2000 |
| hotset | 16 | 846 | 354 | 0.7050 |
| hotset | 64 | 1079 | 121 | 0.8992 |
| hotset | 256 | 1092 | 108 | 0.9100 |
| sequential80x10 | 4 | 0 | 800 | 0.0000 |
| sequential80x10 | 16 | 0 | 800 | 0.0000 |
| sequential80x10 | 64 | 0 | 800 | 0.0000 |
| sequential80x10 | 256 | 720 | 80 | 0.9000 |
| uniform200 | 4 | 20 | 1180 | 0.0167 |
| uniform200 | 16 | 81 | 1119 | 0.0675 |
| uniform200 | 64 | 373 | 827 | 0.3108 |
| uniform200 | 256 | 1000 | 200 | 0.8333 |
| alternating | 4 | 0 | 1200 | 0.0000 |
| alternating | 16 | 0 | 1200 | 0.0000 |
| alternating | 64 | 1150 | 50 | 0.9583 |
| alternating | 256 | 1150 | 50 | 0.9583 |

The sequential trace is exactly IDs 0–79 repeated ten times. At B=64, LRU has zero hits: every page has been displaced before the next cycle reaches it. CLOCK also cannot rescue this cyclic working set at that capacity.

I would ship CLOCK as the low-maintenance baseline for this teaching engine, while documenting that neither policy is scan resistant. A production choice would require a scan-resistant policy and a workload broader than these five synthetic traces. `hotset` and `uniform200` use Python RNG seed 3005; `cycle6` and `alternating` are defined in the harness.

## 500-page scan

| B | Rows | Data pages | Measured reads | Peak pins |
| --- | --- | --- | --- | --- |
| 2 | 9500 | 500 | 502 | 1 |
| 8 | 9500 | 500 | 502 | 1 |
| 64 | 9500 | 500 | 502 | 1 |

The constant 502 reads include 500 data pages, one heap directory and one catalog page. Repeated fetches of a resident data page are hits, not extra disk reads. Scans therefore preserve their cost across these budgets without materializing the table.

## Sources and consequences

Ramakrishnan and Gehrke, ch. 9, supplies the slotted-page capacity and scan baselines. O’Neil et al., SIGMOD 1993 (LRU-K), motivates checking sequential flooding rather than extrapolating a hot-set hit rate. The module document fixes exact byte offsets and CLOCK behavior.
