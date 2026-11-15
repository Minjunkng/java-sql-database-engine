# M2: pull execution, resources, and counters

Every physical operator implements `open()`, `next()`, `close()`, and
`counters()`. The complete plan is constructed and schemas/conditions validated
before opening it. Projection retains bags and order. Join schema is left
followed by right, with duplicate qualified names rejected. Set compatibility
uses positional types rather than column names; VARCHAR output length widens
to the maximum declared length while retaining the left name.

## Budget rule

A single pool owns B physical page buffers. Retained decoded rows reserve
`encoded_length + 48 + 8*column_count` bytes; hash entries additionally reserve
80 bytes, or a more conservative aggregate-state allowance. Reservations evict
unpinned cached pages until resident pages plus ceil(working_bytes/4096) is at
most B. A reservation leaving no I/O frame is rejected. Tuple allocation is
therefore bounded by B, rather than by the input cardinality. JVM runtime,
schemas, plans, cursor positions, and file/run descriptors are metadata, not
database data pages; this is a page-budget instrument, not a process-RSS limit.
Returned tuples are borrowed values transferred to the parent. Filter,
projection, rename, union_all and limit do not retain streams of tuples.
Sort runs instead retain packed record byte arrays, charging encoded length
plus 32 bytes per entry. Merge inputs remain in pinned pool pages, so decoded
column arrays do not multiply the size of every retained merge head.

Blocking work uses phases. A blocking input is first drained to typed slotted
temporary pages and closed, releasing its working set before the parent's own
blocking phase. That conservative schedule makes nested blocking plans work
at B=4. Phase spools are counted I/O; they are not a free in-memory result.
This design trades I/O for predictable composition and is a documented
materialization choice beyond an ideal fully pipelined executor.

## Sort

Run formation retains at most (B-2)*4096 charged bytes of packed records,
including 32 bytes per record for array/list bookkeeping. Java's sort sees
only that bounded list. Typed comparisons read the requested fields directly
from encoded records, including variable-width UTF-8 fields. Each run is
written to a temporary file without decoding and encoding the rows again.

Merge passes merge at most max(2,B-2) runs. Each input cursor pins at most one
packed page in the shared pool. The selected record's page is unpinned before
the record is returned to the parent, and its cursor resumes on the next pull.
Thus at most B-2 input pages are pinned while comparing, and at most B-3 remain
pinned while the parent processes output. A 4084-byte record fits this scheme
at B=4 even when its decoded column-array representation is much larger.
Single leftover runs are carried unchanged. The last merge streams through
next and does not write a final merged file. Close releases all input pins,
including after LIMIT stops a merge before its inputs are exhausted.

The reported `actual_passes` is run formation plus materialized merge levels
plus a streaming merge if two or more runs remain. Reading a single run is not
an extra merge pass. Temporary input spooling is separate I/O. Packed-record
bookkeeping and reserved I/O space mean the ideal `ceil(N/B)` initial-run count
need not hold. Reports provide actual runs/passes alongside the textbook
formula instead of pretending these are identical implementations.

The input can exceed 20*B pages: neither run generation nor the merge fan-in
grows with input size. Run filenames/cursor positions are metadata. All run
files are owned by the creating operator and are deleted on close.

## Joins

* **Block nested loop:** for restartable scan/filter/project/rename/limit/
  union_all inputs, stream an outer block and restart the inner pipeline for
  each block. Counters remain attached to the original plan nodes across
  restarts. Charge at most B-2 pages for the outer and charge the current inner
  tuple separately. Use worst-case row charge to stop filling before pulling
  an outer tuple that would exceed the block. If an input has blocking state,
  spool its output before block processing so the rewind is safe at B=4.
  Every pair is tested exactly once, hence |R|*|S| predicate evaluations.
* **Sort-merge:** externally sort both sides sequentially, spool the sorted
  streams so the two sorts' workspaces do not overlap, and merge using two
  retained-row frames. An equal-key right run is written to disk and rewound
  for every left tuple of that key. This produces the full duplicate cross
  product, including runs larger than RAM. Non-equality conditions fail at
  construction.
* **Grace hash:** partition both sides into B-1 files using deterministic key
  hashes. Build a bounded map on each left partition and probe the matching
  right partition, preserving duplicate lists. The map allowance is B-2
  charged pages, with the probe tuple and one I/O page sharing the remainder.
  Any overflow discards that map and runs block nested loops on that partition
  pair. No unbounded recursion or silently oversized map is used. Partition
  page sizes and overflow count are exposed in operator details.

## Distinct, grouping, and sets

Sort distinct compares adjacent full tuples. Hash distinct partitions on the
full tuple and builds a bounded seen table per partition; overflow uses a
sort on that partition. Sort grouping sorts by grouping keys and keeps one
aggregate state. Hash grouping partitions on grouping keys and keeps bounded
aggregate states per group, again falling back to sort on overflow.

COUNT(*) counts rows; SUM uses a checked 64-bit internal result; AVG uses a
64-bit sum divided with four decimal places (HALF_UP). MIN/MAX compare numbers
or unsigned UTF-8 bytes. Grouping no rows with keys produces no rows. Global
COUNT over no rows produces one zero; other global aggregates over no rows
raise the specified undefined-aggregate error. Internal BIGINT/REAL columns
are supported in temporary files; base table columns remain INT/VARCHAR.

Union_all streams both children in order, opening the second only when needed.
Union is concatenate plus distinct. Intersect and except sort both inputs and
merge without an unbounded set. Optional `intersect_all`/`except_all` implement
multiplicity min and subtraction respectively. Limit stops calling child.next
after n outputs (n=0 pulls no tuples). A blocking child's open may still do
its prescribed preparatory work.

## I/O and comparisons

Only disk calls count as page reads/writes. Dirty writes carry their producing
operator's identity through later eviction/flush. Per-node counters fold in
that node's private sorts/spools while excluding its visible input operators;
totals count each meter once and use the root's output count. Filter counts
once per tuple, regardless of boolean short circuiting. BNL counts every pair.
Sorts count comparator invocations; merge/hash operators count their explicit
key tests/probes and matches. Page-directory/catalog traffic is real I/O, not
synthetically adjusted to match a formula.

The optimizer retains the required textbook formulas:

| Operator | Ideal page I/O |
|---|---|
| BNL | M + ceil(M/(B-2))*N |
| Grace hash | 3*(M+N) |
| Sort | 2*M*(passes-1)+M |
| Sort-merge | sort(M)+sort(N)+M+N |

Directory reads, tuple overhead reducing block/run capacity, phase spools,
cache hits, final streaming, and overflow fallback explain gaps in the measured
costs. REPORT_M2.md gives measurements rather than asserting formula equality.

## Sources and design consequences

1. Graefe, “Volcano—An Extensible and Parallel Query Evaluation System,” IEEE
   TKDE 6(1), 1994: isolate pull iterators, resource ownership and visible
   operator counters instead of executing a whole plan into a list.
2. Shapiro, “Join Processing in Database Systems with Large Main Memories,”
   ACM TODS 11(3), 1986: partition before hash build and make overflow explicit.
3. Ramakrishnan and Gehrke, chs. 12–14: use external runs and block nested-loop
   page formulas as baselines, then account for implementation overhead.
