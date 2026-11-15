# M2 report — measured local synthetic data

Reproduce with `make benchmark`; raw CSVs are in `measurements/`. Every table entry is an actual run except the explicitly labeled textbook formula. Input records have an INT key and a full 200-byte VARCHAR (206 record bytes, 19 records/data page). Output is counted without collecting it.

## Joins: formula versus measured I/O

| Rows/input | Pages/input | B | Algorithm | Ideal I/O | Reads | Writes | Comparisons | Output |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 40 | 3 | 4 | nested_loop_join | 9 | 17 | 0 | 1600 | 40 |
| 40 | 3 | 4 | sort_merge_join | 12 | 113 | 24 | 263 | 40 |
| 40 | 3 | 4 | hash_join | 18 | 28 | 16 | 80 | 40 |
| 40 | 3 | 16 | nested_loop_join | 6 | 8 | 0 | 1600 | 40 |
| 40 | 3 | 16 | sort_merge_join | 12 | 9 | 18 | 197 | 40 |
| 40 | 3 | 16 | hash_join | 18 | 53 | 46 | 80 | 40 |
| 40 | 3 | 64 | nested_loop_join | 6 | 8 | 0 | 1600 | 40 |
| 40 | 3 | 64 | sort_merge_join | 12 | 8 | 18 | 197 | 40 |
| 40 | 3 | 64 | hash_join | 18 | 43 | 74 | 80 | 40 |
| 40 | 3 | 256 | nested_loop_join | 6 | 8 | 0 | 1600 | 40 |
| 40 | 3 | 256 | sort_merge_join | 12 | 8 | 18 | 197 | 40 |
| 40 | 3 | 256 | hash_join | 18 | 8 | 80 | 80 | 40 |
| 160 | 9 | 4 | nested_loop_join | 54 | 125 | 0 | 25600 | 160 |
| 160 | 9 | 4 | sort_merge_join | 72 | 461 | 114 | 1333 | 160 |
| 160 | 9 | 4 | hash_join | 54 | 144 | 86 | 8534 | 160 |
| 160 | 9 | 16 | nested_loop_join | 18 | 20 | 0 | 25600 | 160 |
| 160 | 9 | 16 | sort_merge_join | 36 | 78 | 62 | 797 | 160 |
| 160 | 9 | 16 | hash_join | 54 | 185 | 164 | 320 | 160 |
| 160 | 9 | 64 | nested_loop_join | 18 | 20 | 0 | 25600 | 160 |
| 160 | 9 | 64 | sort_merge_join | 36 | 20 | 54 | 797 | 160 |
| 160 | 9 | 64 | hash_join | 54 | 135 | 132 | 320 | 160 |
| 160 | 9 | 256 | nested_loop_join | 18 | 20 | 0 | 25600 | 160 |
| 160 | 9 | 256 | sort_merge_join | 36 | 20 | 54 | 797 | 160 |
| 160 | 9 | 256 | hash_join | 54 | 159 | 292 | 320 | 160 |
| 500 | 27 | 4 | nested_loop_join | 405 | 968 | 0 | 250000 | 500 |
| 500 | 27 | 4 | sort_merge_join | 324 | 1499 | 416 | 4577 | 500 |
| 500 | 27 | 4 | hash_join | 162 | 562 | 270 | 83334 | 500 |
| 500 | 27 | 16 | nested_loop_join | 81 | 169 | 0 | 250000 | 500 |
| 500 | 27 | 16 | sort_merge_join | 216 | 276 | 216 | 3933 | 500 |
| 500 | 27 | 16 | hash_join | 162 | 618 | 520 | 1000 | 500 |
| 500 | 27 | 64 | nested_loop_join | 54 | 56 | 0 | 250000 | 500 |
| 500 | 27 | 64 | sort_merge_join | 108 | 137 | 162 | 2497 | 500 |
| 500 | 27 | 64 | hash_join | 162 | 237 | 200 | 1000 | 500 |
| 500 | 27 | 256 | nested_loop_join | 54 | 56 | 0 | 250000 | 500 |
| 500 | 27 | 256 | sort_merge_join | 108 | 56 | 162 | 2497 | 500 |
| 500 | 27 | 256 | hash_join | 162 | 494 | 508 | 1000 | 500 |

BNL comparison counts are exactly the square of the input row count for all budgets. Its common path has zero temporary writes and restarts the streaming inner. Directory traffic and decoded-row charges make measured reads larger than the packed-page formula.

Sort-merge includes sequential sort scheduling, phase spools, and spilled duplicate runs. Hash join partitions into B-1 files; small partitions round up to whole pages, so a large B can actually increase its I/O on tiny inputs. At B=4, 9-page build partitions overflow the decoded-row budget and use BNL fallback. The ideal 3(M+N) formula assumes fitting partitions, no page fragmentation and no overflow; those assumptions demonstrably fail here. Cache hits and discarded dirty scratch pages can also reduce disk calls.

## Sort passes and memory

| N | B | Ideal passes | Actual passes | Initial runs | Reads | Writes | Peak frames |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 8 | 4 | 2 | 4 | 5 | 46 | 33 | 4 |
| 32 | 4 | 3 | 6 | 18 | 245 | 195 | 4 |
| 80 | 4 | 4 | 7 | 45 | 694 | 569 | 4 |
| 32 | 8 | 2 | 2 | 6 | 105 | 67 | 8 |
| 80 | 16 | 2 | 2 | 7 | 245 | 163 | 16 |
| 80 | 32 | 2 | 2 | 3 | 242 | 162 | 32 |

At N=80,B=4 the input is twenty times the budget. It completes at a peak of four accounted frames. Actual runs use B-2 pages of charged packed records and merges use pinned packed input pages while reserving parent/I/O space; they are intentionally smaller than ideal packed B-page runs. The final merge streams. Untouched leftover runs are carried rather than rewritten. `DESIGN_M2.md` states this allocation policy; the pass count is measured from the implementation, not replaced with the ideal logarithm.

## Crossover

| Rows/input | B | Measured winner | I/O |
| --- | --- | --- | --- |
| 40 | 4 | nested_loop_join | 17 |
| 40 | 16 | nested_loop_join | 8 |
| 40 | 64 | nested_loop_join | 8 |
| 40 | 256 | nested_loop_join | 8 |
| 160 | 4 | nested_loop_join | 125 |
| 160 | 16 | nested_loop_join | 20 |
| 160 | 64 | nested_loop_join | 20 |
| 160 | 256 | nested_loop_join | 20 |
| 500 | 4 | hash_join | 832 |
| 500 | 16 | nested_loop_join | 169 |
| 500 | 64 | nested_loop_join | 56 |
| 500 | 256 | nested_loop_join | 56 |

For 500 rows/input, the measured winner changes from hash_join to nested_loop_join between B=4 and B=16. At fixed B=4, the measured winner changes from nested_loop_join to hash_join between 160 and 500 rows/input. No exact crossover between unsampled points is claimed. BNL becomes cheaper when its outer fits in fewer charged blocks.

![Join I/O versus frames and size](measurements/m2_crossover.png)

## Forty-percent skew

| Distribution | Output rows | Left pages | Right pages | Fallback partitions | I/O |
| --- | --- | --- | --- | --- | --- |
| uniform | 500 | [9, 9, 9] | [9, 9, 9] | 3 | 832 |
| skew40 | 40300 | [6, 16, 6] | [6, 16, 6] | 3 | 767 |

Forty percent of both skew inputs use key zero. Both experiments overflow at this tight budget, but skew concentrates pages and greatly increases output multiplicity. More output does not force more page writes because output is streamed; partition/block packing and cache effects explain why I/O need not increase with output rows. CPU/predicate comparisons do increase. No duplicate run is assumed to fit RAM.

## Sources and consequences

Graefe, Volcano, TKDE 1994, motivates the pull/close ownership model. Shapiro, TODS 1986, motivates partition-overflow handling. The module’s external-sort and BNL equations are ideal baselines; the measured gaps above identify which assumptions this conservative implementation relaxes.
