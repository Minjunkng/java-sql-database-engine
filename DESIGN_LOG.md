# DESIGN_LOG.md — Retrospective work log, November 8–15, 2026

## Record scope

Retrospective reporting period: **November 8–15, 2026**.
Final verified review checkpoint: **November 15, 2026**.

The dated sections reconstruct the documented Project 2 tasks into the requested
reporting period. The sequence is retrospective; individual session timestamps
were not recorded. The failures, changes, and validation evidence are retained.

Each AI-related example records the mistaken assumption, the observed failure
or inefficiency, how it was found, the correction, and its supporting evidence.
Review/test assumptions are distinguished from implementation defects, and
remaining limitations are marked open. The M3 corrections concern the SQL
semantic/error boundary in `src/db/Main.java`; they do not claim that the SQL
parser in `src/db/Sql.java` was rewritten during this review.

This weekly version focuses on Project 2. Older imported Bonus 1 diary entries
remain in the previous project copy rather than being assigned to these days.

| Module | Numbered examples | Dates |
|---|---:|---|
| M1 | 2 | November 8–9 |
| M2 | 3 | November 9–10 |
| M3 | 3 | November 11–12 |
| M4 | 5 | November 12–15 |

## November 8, 2026 — Baseline, contracts, and storage namespace

**Work covered.** Establish the module boundaries and the uploaded baseline,
then trace how table names become disk filenames. The uploaded implementation
passed all 65 supplied tests, but that did not establish correctness for
uncovered edge cases. The first storage entry records a failure outside those
original tests.

### M1.1 — A valid identifier was assumed to imply a safe table filename

**Where AI went wrong.** The assisted storage design mapped each table directly
to `<name>.db` without reserving the internal catalog filename. Identifier
validation alone could not establish that the file was safe to use as a heap.

**What broke.** `CREATE TABLE catalog(a INT)` reported success. The next insert
treated catalog JSON as heap-directory bytes and failed with a nonsensical page
number. Creation had allowed heap and metadata structures to share `catalog.db`.
An unrelated table remained readable in the probe; the evidence does not show
that every existing table was destroyed.

**How it was found.** The review traced `Store.create`, `saveCatalog`, and
`heap` to their filenames, then executed the CREATE/INSERT/SELECT sequence.
The supplied tests had not exercised an internal-name collision.

**Correction and verification.** Reserve the exact name `catalog` before
allocation or catalog mutation, and use the same rule at the SQL boundary.
`test_06_table_name_cannot_alias_catalog_backing_file` and
`test_reserved_name_rejected_by_sql_check_and_compile` check the corrected
behavior in `tests/test_review_fixes.py`. The page layout itself was unchanged.

**Status:** corrected. The filesystem-identity gap in that first correction
was found separately in M1.2.

### Library boundary checks

Two additional failures crossed module boundaries. Legacy
`project[a](R)` was initially accepted for schema construction but failed after
pruning compared `a` with qualified `R.a`; canonical binding now precedes those
name-set operations. Separately, the bag API retained duplicate left tuples in
plain intersection/difference, while its serialized plans named set operators.
Those outputs now deduplicate. The corresponding tests are the legacy adapter
and bag intersection/difference checks in `tests/test_review_fixes.py`.

## November 9, 2026 — File identity and bounded external sorting

**Work covered.** Check the boundary between case-sensitive catalog names and
filesystem identity, then inspect retained tuple bytes during sorting. These
checks distinguish a valid schema from an implementation that can actually
process it within four frames.

### M1.2 — The first filename fix assumed Java name identity matched filesystem identity

**Where AI went wrong.** Reserving only the literal name `catalog` did not
protect against different filenames resolving to one physical file. Java's
case-sensitive catalog map cannot by itself protect a case-insensitive
filesystem, a hard link, or an existing symlink alias.

**What broke.** A controlled probe made `Case.db` and `case.db` refer to the
same file. Creating the second table was accepted, and inserting into `case`
made the new tuple visible when scanning `Case`. This was quietly incorrect
data sharing between supposedly independent tables.

**How it was found.** The later consistency review inspected the creation
guard and reproduced aliasing with a hard link. This exercised the identity
problem without claiming a native Windows test.

**Correction and verification.** `Store.checkCreateName` now uses filesystem
identity checks before opening/allocating the candidate heap or adding its
catalog entry. It rejects aliases of an existing table or `catalog.db`, and
does not reuse an unregistered nonempty file. The file-alias and metadata-alias
regressions verify rejection and preservation of the original rows. A separate
test verifies that genuinely distinct case-sensitive filenames remain usable.

**Status:** corrected for the tested identity cases. Native Windows execution
was unavailable; the log does not claim it was performed.

### M2.1 — Merge fan-in was bounded by run count but not by decoded row width

**Where AI went wrong.** The initial executor kept a decoded `Object[]` head
for each merge input. Limiting fan-in to two at B=4 looked conservative, but
the retained bytes could still exceed the shared allowance.

**What broke.** Two accepted records with 512 INT fields each occupied 2048
encoded bytes apiece. Under the implementation's decoded charge, each needed
`2048 + 48 + 8*512 = 6192` bytes. Two heads needed 12384 bytes, exceeding the
12288-byte working limit that leaves an I/O frame at B=4. Sorting failed with
`working memory needs too many frames`; the same case succeeded at B=5.

**How it was found.** The review checked actual retained-byte accounting rather
than trusting the reported fan-in. A two-row wide-schema regression isolated
the failure, so it could not be explained by a large input cardinality.

**Correction and verification.** Run formation now retains charged packed
records. Merge inputs stay in counted pinned pages, and comparisons inspect
encoded fields. The selected page is released before its record is passed to
the parent. Tests cover the 512-INT case, maximum 4084-byte records, sorted
output, early LIMIT, pin release, and temporary-file cleanup at B=4.

**Performance consequence still visible.** The current 80-page/B=4 experiment
uses seven passes and peaks at four frames; the full-budget textbook baseline
is four passes. The measured 694 reads and 569 writes are in
`measurements/m2_sort.csv`. Packed heads fixed the width failure, but reserved
frame shares and phase spools still cost I/O. Those costs are not hidden by
changing counters or claiming textbook pass equality.

**Status:** width/budget failure corrected; documented scheduling overhead remains.

## November 10, 2026 — Executor validation and failure output

**Work covered.** Exercise invalid physical-plan field types and execution
failures separately from successful result cases. Check node/field diagnostics,
stdout, stderr, and the point at which the first tuple is requested.

### M2.2 — Casting a plan field was mistaken for validating it

**Where AI went wrong.** The mode helper cast an arbitrary JSON value to
`String` and called `equals`. Its error path assumed that every invalid value
would become an `IllegalArgumentException` with operator context.

**What broke.** A distinct/grouping plan with `mode: null` produced a Java
null-dereference message. A numeric mode produced a class-cast message. The
diagnostics did not identify the offending node and field as M2 requires.

**How it was found.** Negative physical-plan tests varied the JSON field type,
including null, numbers, booleans, arrays, objects, and unsupported strings.
This exposed exceptions bypassing the contextual validation wrapper.

**Correction and verification.** Validate that mode is a string before
checking its allowed values, then raise a field-specific validation error.
`test_07_bad_mode_names_node_and_field` checks both `distinct` and `group_by`.
Validation occurs while constructing the plan, before execution begins.

**Status:** corrected. This does not establish conformance to the separate full
plan JSON schema, which was not attached.

### M2.3 — Opening an iterator was assumed to expose every initial execution error

**Where AI went wrong.** The CLI wrote its JSON prefix after `open()` but
before the root's first `next()`. A blocking operator can still reject its
input while producing its first result.

**What broke.** `SELECT SUM(a) FROM` an empty table wrote the beginning of a
JSON object and then reported an undefined aggregate. The aggregate correctly
failed under M2's no-NULL rules, but stdout contained an incomplete response.

**How it was found.** The consistency review captured stdout and stderr
separately for empty global aggregates instead of checking only the exit code.
This was a CLI/iterator boundary failure that valid-result tests did not reveal.

**Correction and verification.** Fetch the first root result before printing
the JSON prefix, then continue streaming. The regression checks SUM, AVG, MIN,
and MAX through SQL, and SUM through a physical plan: each initial failure has
empty stdout and one error line. Empty COUNT still returns one zero row.

**Status:** corrected for first-pull failures. A failure after rows have already
been emitted can still interrupt a streamed response; this change is not an
all-or-nothing output spool.

## November 11, 2026 — SQL semantic checks and diagnostic consistency

**Work covered.** Compare the SQL check/compile paths with actual execution.
Validate that the front end rejects the same invalid CREATE operations and
retains the required SQL category and source location when reporting errors.

### M3.1 — The first storage correction did not update the independent SQL checker

**Where AI went wrong.** The first AI correction reserved `catalog` in storage
creation, but SQL compile/check had a separate virtual-CREATE path that inserted
schemas directly into an in-memory catalog. Fixing execution alone left that
semantic path inconsistent.

**What became quietly incorrect.** `sql check` could accept
`CREATE TABLE catalog(a INT)` while executing the checked statement rejected
it. No query tuples were wrong in this case; the checker's promise that the
statement passed its semantic rules was wrong.

**How it was found.** The review compared `Main.sql` with `Store.create` after
the storage fix. An isolated boundary replay used the original `Main` classes
with corrected storage and reproduced check exit code 0 versus execution exit
code 1. It is explicitly a replay of the partial correction, not a claim that
this mixed classpath was a separately released complete project.

**Correction and verification.** SQL compile/check now call the shared
`Store.checkCreateName` rule before changing their virtual catalog. This also
applies to detected file aliases. The reserved-name and alias regressions
exercise check, compile, and execution. Exact replay output is recorded in
`docs/design_log_review_evidence.json`.

**Status:** corrected. The fix belongs to M3's semantic boundary even though
the SQL parser in `Sql.java` did not need to change.

### M3.2 — A correct rejection was assumed to be a sufficient SQL diagnostic

**Where AI went wrong.** Some semantic validation raised generic storage/data
exceptions and relied on the outer CLI handler. That lost the category and
source token required by M3's error format.

**What broke.** For `CREATE TABLE DuplicateColumns(a INT,a INT)`, the uploaded
JAR printed `error: duplicate qualified column a`. It rejected the statement,
but omitted the `schema` category and line/column location. The initial
storage-only reserved-name rejection had the same boundary problem.

**How it was found.** Diagnostic probes compared the uploaded JAR and the
corrected JAR on the same invalid SQL, checking the message rather than treating
any nonzero exit as a complete pass.

**Correction and verification.** The SQL CREATE paths wrap semantic
`IllegalArgumentException` failures in `Syntax.Error` using the CREATE token.
The corrected duplicate-column probe reports
`error: schema: duplicate qualified column a at line 1, column 1`.
`docs/design_log_review_evidence.json` contains both outputs; the automated
reserved-name checks also assert category and location. This was an error-path
correction in `Main.java`, not a new SQL grammar feature.

**Status:** corrected for the CREATE semantic paths exercised here.

## November 12, 2026 — SQL subset semantics and predicate preservation

**Work covered.** Resolve the compound-query oracle question against M3's
explicit grammar, then compare optimized and naive query results as bags.
Inspect constants, one-input ON conditions, and multi-relation predicates
rather than testing equijoins alone.

### M3.3 — The AI review initially used the wrong compound-query oracle assumption

**Where AI went wrong.** A SQLite comparison used its whole-compound-query
ORDER BY/LIMIT interpretation as the reference expectation before the M3
document was available. That was not automatically the assignment's subset.
The review kept the observation provisional; it was not a confirmed parser bug.

**What would have been incorrectly changed.** For R.a = [0,1,2] and S.a = [1,2],
`SELECT a FROM R UNION ALL SELECT a FROM S ORDER BY a DESC LIMIT 1` returns
four rows under M3's block-scoped clauses, while the SQLite comparison returns
one. Copying that oracle expectation into the implementation would have broken
the required translation order.

**How it was resolved.** M3 sections 2 and 5 explicitly apply set operators
between complete SELECT blocks. The final block's sort and limit therefore
remain within that block. The existing parser behavior was preserved.

**Correction and verification.** Correct the test expectation and the review
classification. `test_compound_query_keeps_module_three_block_clause_scope`
expects `[[0],[1],[2],[2]]` for the fixture. This is a corrected AI review/test
assumption, not an invented production-code repair.

**Status:** resolved by the supplied module contract.

### M4.1 — Join enumeration quietly discarded predicates that were not binary edges

**Where AI went wrong.** The enumerator treated every ON predicate as something
that had to touch both sides of a DP split. Constants and single-input
predicates never qualified, and no residual application preserved them.

**What broke.** On the three-row R/two-row S fixture,
`JOIN S ON 1 = 0` returned all six pairs instead of zero. `ON R.a > 0` returned
six rather than four pairs; `ON S.a > 1` returned six rather than three.
These were silent wrong answers, while `--no-opt` returned the correct bags.

**How it was found.** Counterexamples compared optimized execution with both
the naive plan and the independent SQLite bag oracle, including ON conditions
that did not look like the usual equijoin test case.

**Correction and verification.** Apply constant and single-input conditions
once above a suitable leaf and preserve evaluable cross-input predicates during
enumeration. Related three-relation OR conditions also needed necessary
Cartesian subsets; graph connectivity alone did not guarantee a usable pair.
The constant/single-input/three-relation regressions and rule-disable matrix
check that the predicates survive different rewrite settings.

**Status:** corrected. Recognizing an equality edge is not a substitute for
preserving the complete original condition.

## November 13, 2026 — Rewrite preconditions and global aggregation

**Work covered.** Check transformations that change row creation on empty
input. Verify grouping semantics through the logical-plan interface and prevent
a constant filter from crossing an unsafe aggregation boundary.

### M4.2 — A vacuously true grouping-key test allowed an unsafe pushdown

**Where AI went wrong.** The GROUP BY rule checked whether grouping keys
contained all predicate references. For a keyless group and a constant
predicate, both sets were empty, so that test succeeded.

**What broke.** A logical filter `1 = 0` above a global COUNT should remove the
one count row, yielding `[]`. Pushing the filter into the input instead left
the aggregate emitting `[[0]]`. This changed the number of result rows.

**How it was found.** The review used M4's logical JSON interface directly.
The SQL subset's restriction on HAVING without GROUP BY does not protect an
optimizer that also accepts supplied logical plans.

**Correction and verification.** Exclude keyless grouping from that pushdown
rule; filtering its input is not equivalent to filtering the row it creates
on empty input. `test_04_filter_above_global_count_stays_above_it` checks the
optimized and naive plans against the correct empty result.

**Status:** corrected. An empty reference set does not make every relational
rewrite safe.

## November 14, 2026 — Projection demand and positional semantics

**Work covered.** Trace demand through join-order restoration projections and
remove unused data after filtering. Preserve aliases, union positions, and the
full tuple identity required by set operations.

### M4.3 — A restoration projection stopped column demand and kept unnecessary work

**Where AI went wrong.** The first pruning implementation treated every column
listed by an existing projection as demanded. It ignored the subset actually
needed by that projection's ancestors. A projection inserted to restore join
column order consequently blocked useful pruning.

**What was quietly inefficient.** Query values could still be
correct, so result-only tests passed. However, unused columns such as
`Dept.title` remained in join inputs, increasing retained tuple width and
potential intermediate/spill work. The rule-6 transformation was incomplete.

**How it was found.** The consistency review inspected actual physical plans
for a query selecting only an employee name while joining and filtering on
other fields. The extra restoration project requested the original wide schema.

**Correction and verification.** Keep only demanded projection output
positions, map aliases back to their input columns, and pass that reduced
demand down. Preserve surviving position order for union_all and do not alter
the full-tuple identity used by set operations. Tests check correct result bags,
that consumed filter-only columns are unavailable at the optimized join,
duplicate source aliases, union positions, and set identity.

**Status:** corrected. This establishes the removed columns and preserved
semantics; no unmeasured wall-time speedup is claimed.

## November 15, 2026 — Cost estimates, measured performance, and closeout

**Work covered.** Compare estimated work with the scans actually required to
produce filtered input. Review measured alternatives where the ideal model
still chooses a slower plan, and record verification and unavailable grading
inputs without presenting pending work as completed.

### M4.4 — Producing filtered input was incorrectly treated as free

**Where AI went wrong.** Join formulas used the child's reduced output pages,
while `pipelineExtra` skipped filter/project nodes and returned zero at their
base scan. The pages read to produce those smaller streams disappeared from
the cumulative join cost.

**What broke.** A controlled case scanned a 14-page table, filtered it to one
row, and joined it with a one-row table. The filter retained estimated cost 14
but its parent join had estimated cost 2. Actual execution performed 17 reads.
Directory traffic can explain part of a measured gap, but not omitting the
required base scan from the cumulative production estimate.

**How it was found.** The review compared estimates at adjacent nodes against
the work needed to obtain each stream, rather than looking only at the chosen
join name or its final output cardinality.

**Correction and verification.** Add scan-production work not already counted
by a join's input-page terms, and repeat it for a restarted BNL inner. Keep
the published primitive formulas unchanged. The filtered-input regression
checks the parent includes that work. Java optimizer checks retain the given
530-cost DP winner, correct the printed alternative's arithmetic to 650, and
check a five-page outer plus three fourteen-page inner scans costs 47.

**Status:** corrected for this omission. Phase spools, frame shares, caching,
and overflow still make the ideal model different from measured execution.

### M4.5 — Accurate marginal statistics still led to a slower chosen plan

**Where the AI-assisted model falls short.** Exact per-column statistics were
insufficient to justify multiplying correlated probabilities or assuming the
lowest ideal cost would also mean the lowest measured I/O.

**What remains inefficient.** In the current synthetic experiment, a=b in a
1000-row table. Each `<60` marginal keeps 60%, but the conjunction keeps 600
rows rather than the independence estimate of 360. At B=8 the chosen hash
join costs 1687 I/Os; the forced sort-merge alternative costs 807 and BNL costs
909. The chosen algorithm is about 2.09 times the measured best alternative.

**How it was found.** `tools/correlation_experiment.py` executes alternatives
with the same filters/projections and checks their output row counts. Current
data are in `measurements/m4_correlation.csv`,
`measurements/m4_correlation.json`, and `measurements/m4_correlation_plan.json`.
These values replace stale figures in the previous log.

**What would be needed next.** Joint statistics or a recorded functional
dependency would improve the conjunction estimate. Calibrating frame shares,
spooling, and overflow costs is also needed; the experiment does not show
that independence alone caused every extra I/O.

**Status:** open, measured performance limitation. Correct result bags and
budget checks do not prove that the optimizer selected the cheapest plan.

### Trace provenance and pending grading inputs

The overview describes three published traces plus two hidden; M1 describes
five published plus two hidden. No actual instructor trace files were attached.
The five bundled inputs are explicitly synthetic, with saved bytes, hashes,
and measurements. They are not claimed to complete the official trace suite.

The trace runner processes exactly the supplied files and rejects missing
ones. Three actual public files should be measured as three, without creating
two more official-looking inputs. Hidden results, the external PostgreSQL
comparison, instructor workload results, checkpoint tags, and oral checks are
not recorded as completed. See `TRACE_STATUS.txt` and
`measurements/trace_provenance.json`.

### Verification record

The latest application test run passed 90 tests, with actual output in
`TEST_RESULTS.txt`. The cumulative ZIP was also applied over a fresh extraction
of the original upload; its added regression checks passed and its rebuilt
application classes matched the tested JAR. This design-log revision changes
documentation and saved diagnostic evidence, not the application code; it
does not claim a newly repeated 90-test run solely for a Markdown edit.

Useful reproduction commands from the project directory:

```sh
make clean all test
python3 -m unittest discover -s tests -p test_review_fixes.py -v
python3 tools/project2_benchmark.py --output measurements
python3 tools/correlation_experiment.py --output measurements
```

`docs/design_log_review_evidence.json` contains the SQL diagnostic comparison
and explicitly described boundary replay used for M3.1 and M3.2. Reports retain
the measured I/O rather than changing counters to make ideal formulas appear
to match.

### Building the application JAR

From the project directory, use the existing Makefile:

```sh
make clean
make jar
java -jar project2.jar --help
```

`make jar` first compiles application sources when necessary and then runs
`tools/package_jar.py`. The output is `project2.jar` in the project root, with
`db.Main` as its entry point. Building requires a JDK 17 or newer, Python 3,
and Make. Run `make test` separately when validating code changes; the jar
target itself does not run the test suite.
