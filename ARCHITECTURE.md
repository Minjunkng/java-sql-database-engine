# Integrated database architecture

The four independent tools share one Java package and communicate using plain
JSON-compatible maps. They are also exposed by the `db.Main` shell in one JAR.
No tool invokes an external engine to implement a query.

```mermaid
flowchart TD
    Q["SQL / EXPLAIN"] --> S["M3: tokens, syntax, binding"]
    S --> L["Logical plan JSON"]
    L --> O["M4: rewrites, estimates, DP"]
    O --> P["Physical plan JSON"]
    P --> E["M2: pull iterators"]
    E --> T["M1: shared pool and pages"]
    T --> C["Catalog and table files"]
    C --> O
```

| Boundary | Contract |
|---|---|
| M3 → M4 | scan/select/project/join/cross/rename/group_by/distinct/sort/limit/set nodes |
| M4 → M2 | seqscan/filter/project/rename/group_by/sort/limit plus physical join names and set nodes |
| M2 → M1 | typed heap scan/RID API; temporary page streams; one shared frame budget |
| Catalog → M3/M4 | ordered schema, live counts, data-page counts, optional exact statistics |
| Operators → CLI | streamed tuples, per-node counters, close-time resource and budget metrics |

Unary nodes use `child`, binary nodes use `left/right`. Predicates are textual
hand-written-parser inputs. Rename uses `to`; projection uses `columns` and
optional positional `aliases`; sort uses `[column,direction]` keys; limit uses
`n`. Aggregates accept `[function,column]` or `[function,column,alias]`. Physical
hash/merge joins require one cross-side equality; additional logical predicates
are preserved by filters. Estimates are extra metadata and do not change
executor semantics. Both compiler and optimizer reject bad names/types before
opening a physical plan.

Each shell statement opens the page-backed catalog using the session's current
frame setting. DDL and insertion use M1 directly; queries use M3 → M4 → M2 → M1.
ANALYZE invokes M4 over M1/M2 external sorting. Changing frames applies to the
next statement. EXPLAIN compiles/plans without reading table tuples. EXPLAIN
ANALYZE runs once and reports actual counts/q-error beside estimates.

## Independent contracts and legacy integration

The executor consumes manually written physical JSON. The optimizer consumes
logical JSON without parsing SQL. SQL parse needs no catalog; compile/check
need schemas only. The storage trace tool is independent of all later modules.
The old RA tree has an adapter to the same logical JSON and lossless AST JSON;
the old CLI and original tests are retained separately from SQL bag behavior.

New database/input/temp file I/O is centralized in Storage. Files are opened
under an explicit database directory. A disk/page pair keys the cache. The
single pool attributes writes at the eventual disk call, even if a different
operator triggered eviction. A complete execution closes every operator,
flushes surviving dirty pages, verifies no pins/working reservations remain,
and deletes all operator-owned temporary files. Input errors report stderr and
nonzero status; partial loads retain earlier valid rows, as documented.

## What I would change in a second implementation

The strongest improvement would be extending packed, byte-oriented working
tuples to join blocks and hash tables. Sort now retains packed records and
compares merge heads in pinned pool pages. The remaining decoded Object arrays
still reduce useful rows per join block and hash build. Using one packed frame
arena throughout would align useful memory with the handout's page formulas,
reduce allocation pressure, and make the budget proof easier to inspect.

Second, I would build a resource scheduler with explicit iterator suspension and
rewindable/materialized properties. The current phase spools make arbitrarily
nested blockers predictable at B=4, but write intermediates that a more
sophisticated executor could pipeline. A scheduler could lend unused frames
between operators and fuse the final sort merge with a merge join. That should
precede tuning hash functions: currently extra data movement dominates many
small workloads.

Third, the optimizer should extend its required formulas and scan-production
corrections to model further implementation choices: directory traffic, decoded tuple
charge, phase boundaries and skew overflow. Keep multiple subset alternatives
for sorted orders and materialization properties instead of a single winner.
The local correlated-column experiment illustrates why marginal histograms
alone cannot fix all choices: functional dependencies or multicolumn MCV/NDV
statistics are needed for the selectivity, and calibrated physical costs are
needed to turn those estimates into reliable choices.

Finally, I would make catalog rewrites atomic, add a manifest/version header,
and separate command transport from human diagnostics. Transactions, recovery,
concurrency, indexes and nullable types would require new contracts; they are
not silently approximated by the present single-process teaching engine.
