# M4 report — measured local synthetic workload

The twenty queries and their generated input are reproducible with `make benchmark`. These are **not** the missing instructor dataset/queries. The optimized and written-order BNL baseline runs agree on result row counts; the regression suite separately checks full result bags. `tools/run_workload.py` checks full bags for a supplied workload and can compare against PostgreSQL.

## Cardinality estimates

There are 136 finite per-node q-errors, median 1.0, worst 75.0, with 0 infinite errors. The full per-node table is `measurements/m4_estimates.csv`. Q-error is max(estimate/actual, actual/estimate); zero versus nonzero is infinity, both zero is one. The specified minimum-one estimate can itself cause infinite error for an empty result.

| Query | Node | Operator | Estimated | Actual outputs | Q-error |
| --- | --- | --- | --- | --- | --- |
| 13 | 0.0 | project | 600.0 | 8 | 75.0 |
| 13 | 0.0.0 | sort | 600.0 | 8 | 75.0 |
| 12 | 0 | distinct | 420.0 | 10 | 42.0 |
| 6 | 0 | project | 2.0 | 30 | 15.0 |
| 6 | 0.0 | filter | 2.0 | 30 | 15.0 |
| 7 | 0 | project | 6.0 | 60 | 10.0 |
| 7 | 0.0 | filter | 6.0 | 60 | 10.0 |
| 8 | 0 | project | 24.0 | 120 | 5.0 |
| 8 | 0.0 | filter | 24.0 | 120 | 5.0 |
| 9 | 0 | project | 96.0 | 240 | 2.5 |
| 9 | 0.0 | filter | 96.0 | 240 | 2.5 |
| 15 | 0 | rename | 4.0 | 10 | 2.5 |

Counters count tuples actually returned. Short-circuit LIMIT can prevent a descendant from reaching its full relation cardinality, and a restarted BNL input can return tuples multiple times; these are work-count effects as well as estimation error. Interpret such nodes with their physical context, not as proof of a histogram defect.

## Does optimization pay?

| Query | Rows | Optimized I/O | Baseline I/O | Baseline / optimized |
| --- | --- | --- | --- | --- |
| 1 | 30 | 25 | 92 | 3.68 |
| 2 | 60 | 25 | 92 | 3.68 |
| 3 | 120 | 25 | 92 | 3.68 |
| 4 | 240 | 25 | 92 | 3.68 |
| 5 | 480 | 25 | 92 | 3.68 |
| 6 | 30 | 23 | 23 | 1.0 |
| 7 | 60 | 23 | 23 | 1.0 |
| 8 | 120 | 23 | 23 | 1.0 |
| 9 | 240 | 23 | 23 | 1.0 |
| 10 | 480 | 23 | 23 | 1.0 |
| 11 | 10 | 31 | 266 | 8.580645 |
| 12 | 10 | 31 | 31 | 1.0 |
| 13 | 8 | 33 | 257 | 7.787879 |
| 14 | 234 | 25 | 92 | 3.68 |
| 15 | 10 | 31 | 266 | 8.580645 |
| 16 | 30 | 7 | 7 | 1.0 |
| 17 | 40 | 4 | 4 | 1.0 |
| 18 | 30 | 25 | 92 | 3.68 |
| 19 | 30 | 33 | 956 | 28.969697 |
| 20 | 4 | 38 | 27948 | 735.473684 |

Observed ratio range: 1.0000–735.4737. Values below one mean the chosen optimized plan lost. Optimizer success is measured here, not assumed from its lower estimated cost.

## Rule ablation

| Disabled rule | I/O with all rules | I/O without this rule | Without minus with |
| --- | --- | --- | --- |
| 1 | 498 | 577 | 79 |
| 2 | 498 | 577 | 79 |
| 3 | 498 | 584 | 86 |
| 4 | 498 | 498 | 0 |
| 5 | 498 | 498 | 0 |
| 6 | 498 | 1236 | 738 |
| 7 | 498 | 498 | 0 |

Splitting/pushdown/cross-to-join avoid expensive Cartesian intermediates in the comma-join queries. A rule with zero delta is not automatically useless: this small workload may expose no extra physical page I/O after caching or another equivalent rewrite. Projection can change both materialized widths and algorithm choice; the measured effect must include both.

## Correlation and an actually worse physical choice

Reproduce separately with `python3 tools/correlation_experiment.py --output measurements`.

```sql
SELECT Correlated.id, Correlated.pad, Partner.pad AS other FROM Correlated JOIN Partner ON Correlated.id = Partner.id WHERE Correlated.a < 60 AND Correlated.b < 60;
```

At B=8, a=b exactly in the 1,000-row Correlated table. Each marginal predicate `<60` keeps 0.6; multiplying them predicts 360 rows, while the conjunction actually keeps 600 (q-error 1.6667). Exact marginal histograms cannot represent this dependence.

| Algorithm | Measured I/O | Chosen |
| --- | --- | --- |
| nested_loop_join | 909 | False |
| hash_join | 1687 | True |
| sort_merge_join | 807 | False |

The chosen hash_join uses 2.0905 times the I/O of sort_merge_join. The alternatives retain the same pushdowns/projections. Raw runs and the chosen estimated plan are in `m4_correlation.csv` and `m4_correlation_plan.json`. This establishes a bad measured algorithm choice; the whole loss is not attributed to independence alone because hash overflow and the idealized cost model also contribute. A functional dependency a→b, a multicolumn histogram, or joint most-common-value statistics would repair the conjunction estimate; an overflow-aware calibrated cost model is also needed.

## Full four-table DP table

| Leaf subset | Best cost | Best plan |
| --- | --- | --- |
| [0] | 22.0 | Emp |
| [1] | 1.0 | Dept |
| [2] | 1.0 | Other |
| [3] | 1.0 | Tiny |
| [0, 1] | 23.0 | (Dept nested_loop_join Emp) |
| [0, 2] | 23.0 | (Other nested_loop_join Emp) |
| [1, 2] | None | no predicate, skipped |
| [0, 3] | None | no predicate, skipped |
| [1, 3] | None | no predicate, skipped |
| [2, 3] | 2.0 | (Tiny nested_loop_join Other) |
| [0, 1, 2] | 26.0 | ((Other nested_loop_join Emp) nested_loop_join Dept) |
| [0, 1, 3] | None | no predicate, skipped |
| [0, 2, 3] | 25.0 | ((Tiny nested_loop_join Other) nested_loop_join Emp) |
| [1, 2, 3] | None | no predicate, skipped |
| [0, 1, 2, 3] | 27.0 | (((Tiny nested_loop_join Other) nested_loop_join Emp) nested_loop_join Dept) |

Leaf order is Emp, Dept, Other, Tiny. All 15 nonempty subsets are printed; disconnected subsets are explicitly skipped in this connected join graph. The unabridged winning plan for every subset is in the JSON file.

## Sources and consequences

Selinger et al., SIGMOD 1979, motivates subset DP and makes every considered final-right-relation split inspectable. Leis et al., PVLDB 2015, motivates per-node q-error and checking physical alternatives rather than explaining away a bad plan. The M4 handout supplies the required independence formulas and ideal I/O model.

The instructor workload and PostgreSQL reference run remain pending until their data/connection are supplied. These local results are not substituted for those required external experiments.
