# COMP 3005 — Project 2 database system

VIDEO WALKTHROUGH https://youtu.be/MrxQ4i-Aip0
Note: these are mainly just an explanation through tests and implementation through CLI, the "meat" of the work is not shown, just that it runs, however I do show the functions albeit briefly.

This extends the supplied Java Bonus 1 project with page storage, a bounded
pull executor, a hand-written SQL front end, an optimizer, and a SQL shell.
Java 17+ is the only runtime dependency. Python 3 runs the tests/measurements.
There is no database library, parser generator, regex lexer, or pandas in the
implementation. Existing Bonus 1 commands and tests remain available.

## Build and run

```sh
make
make test
make jar
java -jar project2.jar --help
./database --db demo-db --file examples/project2/demo.sql --frames 4
```

The ZIP includes `project2.jar`; rebuilding it requires a JDK and Python 3. `tools/java.sh`
also supports environments exposing the compiler module without `javac`.
On a system that drops executable bits, use `sh storage ...`, `sh database ...`,
etc. The wrappers resolve their own directory and work from any working directory.
Database directories and input filenames are relative to your current directory.

When applying a replacement-files ZIP, copy its contents into this project
directory and run `make clean all test` to replace any previously compiled
classes. The included `project2.jar` is also rebuilt for this revision.

## Independent module interfaces

```sh
./storage create-table --db mydb --name R --schema 'a:INT,b:VARCHAR(20),c:INT'
./storage load --db mydb --table R --file r.csv
./storage scan --db mydb --table R --frames 8 --json
./storage layout --db mydb --table R --page 1
./storage trace --db mydb --file trace.txt --frames 16 --policy clock --json

./sql parse --query 'SELECT a FROM R WHERE c > 3' --explain
./sql compile --db mydb --file q.sql --json > logical.json
./sql check --db mydb --file q.sql
./opt analyze --db mydb --table R --buckets 20 --frames 4
./opt plan --db mydb --logical logical.json --frames 4 --json > physical.json
./opt explain --db mydb --logical logical.json --frames 4
./opt dp-table --db mydb --logical logical.json --frames 4
./exec run --db mydb --plan physical.json --frames 4 --json
./exec trace --db mydb --plan physical.json --frames 4
```

`--catalog DIR` is accepted as a compatibility synonym for `--db DIR`.
Multiple compiled statements produce a JSON array; a single query produces
one plan object. Execute multi-statement scripts with `database --file`.
`sql check` checks without changing the database, including CREATE definitions
in the same file. Compile/check do not insert records or execute queries.

The shell accepts the specified SQL subset, `EXPLAIN`, `EXPLAIN ANALYZE`,
`ANALYZE table`, `SET frames = n`, and `LOAD table FROM 'file.csv'`.
Terminate interactive statements with `;`; use `exit` or `\q` to leave.
Errors go to stderr without a stack trace. Set `-Ddb.debug=true` when invoking
Java directly to request a debugging trace.

`exec run` and executed SQL stream rows directly into the JSON response, so
printing results does not collect the entire result in memory. `--count-only`
suppresses row printing while still pulling every output tuple and reporting
`row_count`. `totals.tuples_out` is the root's count, not the sum of every
operator's output. The `operators` array contains per-plan-node counters,
cardinality estimates when available, and spill/pass details. `memory` records
budget/accounting peaks and resource balances at close. `wall_ms` is diagnostic
and is excluded from determinism checks.
The first result is fetched before the JSON prefix, so undefined aggregates on
empty input fail without printing a partial response. Responses still stream;
a failure after rows have already been emitted can interrupt that response.


## Memory and performance choices

One shared frame budget accounts for cached pages and retained tuple working
sets. Blocking descendants are drained before a parent's blocking phase;
intermediates that must survive that boundary use paged temporary files.
The common block nested-loop path streams its outer and restarts a pipelined
inner. Complex blocking inputs use a disk spool to make rewinding safe.
Grace hash join falls back to block nested loops for oversized partitions.
Hash grouping/distinct use bounded hash tables, with external-sort fallback.
Sort-merge duplicate groups spill to disk, so duplicate runs need not fit RAM.

The implementation deliberately reserves room for packed sort bookkeeping,
decoded join state, parent output, and I/O. Its sort run sizes/fan-in and join block capacities
can therefore be smaller than the idealized formulas assuming B packed data
pages. Additional phase spools also cost I/O. The optimizer implements the
handout's cost formulas; reports show the resulting prediction gaps rather
than altering measured counters to match a formula. See DESIGN_M2.md and
SPEC_NOTES.md before interpreting performance results.

## Tests and reports

```sh
make test                    # Original regressions + new contract/oracle tests
make benchmark               # Local synthetic M1/M2/M4 measurements
python3 tools/correlation_experiment.py --output measurements
python3 tools/run_workload.py --db mydb --queries instructor.sql --frames 32 \
  --output instructor-results
# Optional: compare full bags against a separately loaded PostgreSQL instance:
python3 tools/run_workload.py --db mydb --queries instructor.sql --frames 32 \
  --output instructor-results --postgres 'postgresql://HOST/DATABASE'
```

Only the **test oracle** uses Python's SQLite module. The Java system and its
measurements never invoke SQLite/PostgreSQL to implement an operator.
Matplotlib is optional for regenerating the crossover PNG.

`REPORT_M1.md`, `REPORT_M2.md`, and `REPORT_M4.md` summarize actual local
measurements; CSV/JSON data and the crossover plot are in `measurements/`.
These are explicitly synthetic experiments. The instructor's actual traces,
twenty-query dataset, hidden integration workload, OpenStack PostgreSQL
instance, and oral assessment were not in the supplied files. Their results
cannot be represented as completed or passed. Use the workload runner for
those experiments. No GitHub push or checkpoint tag is implied by this ZIP.

Trace availability and the conflicting published/hidden counts are recorded
in `TRACE_STATUS.txt`. The five bundled files in `measurements/synthetic_traces`
are generated tests with recorded hashes, not instructor traces. If your course
provides only three files, measure those three; the hidden files remain pending.
`tools/run_traces.py` accepts any explicit file list without filling gaps:

```sh
python3 tools/run_traces.py path/to/public1.txt path/to/public2.txt path/to/public3.txt \
  --source instructor --output measurements/provided_trace_results.csv
```

Replace the example paths with actual downloaded files. The source flag is a
provenance declaration; results include each supplied file's SHA-256. Official
trace inputs are not bundled and cannot be inferred from the publication count.


## Source map

| File | Role |
|---|---|
| `src/RATree.java` | Original RA value/AST model, JSON round trips, logical-plan adapter |
| `src/RALexer.java` | Original hand-written RA scanner |
| `src/RAParser.java` | Original RA parser and standalone condition API |
| `src/RAOperators.java` | Original pure operators; source callback and bag API |
| `src/RA.java` | Compatible Bonus 1 I/O/CLI adapter |
| `src/db/Storage.java` | File I/O, disk pages, buffer pool, heap, catalog, temporary pages |
| `src/db/Data.java` | Schemas, byte layouts, tuple codecs and typed comparison |
| `src/db/Syntax.java` | Shared SQL/plan condition lexer, AST and evaluator |
| `src/db/Sql.java` | SQL syntax tree, scopes, type checking, logical translation |
| `src/db/Execution.java` | Physical iterators, spilling algorithms and counters |
| `src/db/Optimizer.java` | ANALYZE, rewrites, estimates, left-deep DP enumeration |
| `src/db/Main.java` | Module commands and integrated shell |

The old README, grammar, report, examples, benchmark data, and design log are
preserved. The old CLI retains its original set semantics for compatibility;
Project 2 projection and `RAOperators.evaluateBags` retain duplicates. No
original regression was weakened to accommodate SQL bag semantics.
