# M4: statistics, rewrites, and join enumeration

## Exact, persistent statistics

ANALYZE scans the heap once to a typed, bounded temporary relation, counting
live tuples and encoded bytes. It then externally sorts that spool by each
column separately. No column or NDV set is materialized into an unbounded Java
collection. Each sorted stream computes exact NDV, min/max and equi-depth
buckets with roughly n/k tuples each. With fewer than k rows there are n
nonempty buckets. A value can span adjacent buckets; equality sums contributions
from every containing bucket, avoiding boundary-value undercounting.

The catalog's table.statistics object holds n_tuples, n_pages (data only), width
(average actual encoded bytes), requested bucket count, and columns keyed by
unqualified base name. A column object contains ndv, min, max and hist; each
bucket contains min, max, count, ndv. No timestamps/random samples make repeated
ANALYZE differ. Insert/delete/load invalidate statistics. Qualified aliases map
to the same base-column marginal statistics while remaining separate plan
columns. Schemas and catalog metadata are not tuple workspaces.

## Selectivities and estimates

Equality to a literal uses sum(count/(n*bucket_ndv)) over matching buckets;
without a histogram it uses 1/ndv. Outside all bucket ranges it is zero before
the handout's minimum-one cardinality clamp. Range predicates sum whole buckets
plus a linear numeric fraction in an overlapping bucket. Singleton buckets
are exact for strict equality/ranges. VARCHAR interior interpolation uses 0.5
since no scalar spacing assumption is supplied; ordering and boundary tests
still use UTF-8 byte order.

AND multiplies, OR uses p+q-p*q, and NOT uses 1-p, clamped to [0,1]. Column
join equality uses rows(left)*rows(right)/max(ndv(leftkey),ndv(rightkey)); other
join predicates use 0.1. Repeated conjuncts may be correlated; they are not
silently assumed to convey independent evidence in the report.

Output rows round up and clamp to at least one, except a known LIMIT 0 can
estimate zero. Pages use ceil(rows*width/4096), with a minimum of one for cost
estimation. Joins add widths. Projection reduces width in proportion to selected
schema widths. Group row estimates multiply grouping NDVs, capped at input
rows. Distinct conservatively estimates 0.7*input rows. These last heuristics
are explicit defaults, not exact cardinalities.

Without ANALYZE, use the catalog's live row/data-page counts, average VARCHAR
length n/2, and NDV min(10,rows) with floor 1. There is no dependency on prior
ANALYZE for plan validity.

## Seven rewrites

1. Split conjunctions in selects, and in ON clauses when appropriate.
2. Push a predicate below join/cross only when all its references belong to
   that side. Never push an aggregate predicate into a scan.
3. Turn cross plus a cross-side equality into join. Preserve other predicates
   as residual filters or BNL conditions.
4. Push selection through rename with exact column remapping, and through
   union/union_all with positional right-branch remapping.
5. Push HAVING below group_by only if grouping keys are nonempty and its
   references are all grouping keys. Keyless aggregation produces one row on
   empty input, so moving a false constant below it changes the result.
6. Propagate column demand downwards, retaining every predicate, key, aggregate
   input and sort column. Insert projects at branch boundaries. Do not push a
   reduced identity through distinct, union, intersect or except; that would
   change which tuples are duplicates. Preserve set-branch positional mapping.
   A projection must pass only its demanded output positions to its child,
   translating aliases to source columns. This also applies to projections
   inserted to restore column order after join enumeration. Preserve surviving
   column order so union_all branches retain positional compatibility.
7. Remove an identity projection only when order/names also match; collapse
   consecutive filters after pushdown has finished.

`--disable-rule N` independently disables each numbered rule for ablation.
ORDER BY on an unselected column is lowered beneath projection before these
optional rules; that is required to execute the canonical SQL logical plan.
Logical input is copied, so planning never modifies a caller's plan object.
Legacy unqualified references are resolved against each input schema before
name-set operations. This keeps projection pruning and predicate scheduling
consistent with the qualified names emitted by M3. Explicit output aliases
and existing aggregate names retain their meaning.

## Costs and left-deep DP

The required M2 textbook I/O formulas are implemented literally, including
external sort passes and B-2 BNL blocks. Scan page estimates exclude directory
pages. CPU is not costed. `est_cost` is a cumulative estimate; streaming input
scan cost already included in a join's M,N terms is not added again. A previously
computed join/intermediate adds its production cost before its next consumption.
This reproduces the distinction between a two-base-table join cost and a later
join that consumes an earlier intermediate. Actual execution can incur extra
phase-spool, object-workspace, directory, cache and overflow costs; see M2.

A filter or projection can reduce output pages without reducing the scan
needed to produce them. For a scan pipeline, add max(0, production_cost minus
output_pages) to the join formula, whose input-page term already accounts for
one consumption. A restartable BNL inner repeats that correction for each
outer block. Both corrections are zero for unfiltered base scans, preserving
the specified join formulas and the worked 530-cost DP winner. The printed
alternative in M4 is 650 under its ceiling formula, as SPEC_NOTES.md explains.

Flatten an inner join/cross region into leaves and conjunctive predicates.
Apply constant and one-input ON predicates exactly once above an appropriate
leaf; they are not edges and must not disappear during enumeration. For up to
six leaves, keep one best plan per subset and consider each possible final
right relation. An edge is usable when its references are available and it
connects both sides of the proposed split. Connected binary graphs skip
disconnected subsets; disconnected queries allow Cartesian products when no
connected alternative exists. A predicate touching three or more leaves may
require an intermediate Cartesian subset before all its references are in
scope; such predicates are retained and those necessary subsets are allowed.
The right side is always one leaf, so the tree is left-deep.
For larger regions, recursively optimize written-order subregions.

For every split, evaluate BNL, Grace hash, and sort-merge costs when there is
an equijoin edge. Non-equality joins use BNL. Multiple predicates use one equality
as a hash/merge key and preserve the others as residual filters; BNL can test
the full condition. Fixed enumeration/algorithm order breaks ties reproducibly.
A projection restores the logical column order if join order changes. DP rows
contain every subset, its winner/cost, or a skipped marker. The four-table table
is saved in measurements/m4_dp_four_tables.json.

Left-deep search has O(n*2^n) splits rather than enumerating all bushy partitions,
and can pipeline a left input. It gives up bushy trees that join two selective
subgraphs independently; it also tracks no alternative sorted-order property.
This is a deliberate restriction, not exhaustive global optimization.

## Sources and design consequences

1. Selinger et al., “Access Path Selection in a Relational Database Management
   System,” SIGMOD 1979: memoize best subset plans and make join order an explicit
   search, with deterministic cost-based algorithm choice.
2. Leis et al., “How Good Are Query Optimizers, Really?”, PVLDB 9(3), 2015:
   measure cardinality error independently from elapsed time and compare actual
   alternatives when a correlation defeats the marginal statistics.
3. Garcia-Molina, Ullman and Widom, *Database Systems: The Complete Book*,
   ch. 16: use algebraic preconditions for pushdown, not textual rearrangement.

The handout's DP alternative contains an arithmetic inconsistency documented
in SPEC_NOTES.md; the implementation uses the stated BNL ceiling formula.
