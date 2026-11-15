# M3: SQL front end

`Syntax.lex` is a character scanner shared by SQL and plan predicates. It emits
identifiers, signed integers, decoded strings, punctuation and maximal-munch
comparisons with line/column positions. Keywords compare case insensitively;
identifier spelling is preserved. `--` comments and doubled string quotes are
handled without regexes. The parser is recursive descent, with separate
or/and/not/comparison functions and a left-folding set-expression production.
No file I/O or printing occurs in lexer, parser, semantic pass or translator.

`sql parse --explain` exposes the catalog-independent syntax tree. Compile and
check then resolve that tree using the page-backed catalog. Multiple statements
are parsed completely; check/compile keep CREATE schemas only in a temporary
catalog view and never persist their effects.

## Scope and types

Each FROM entry contributes an insertion-ordered alias-to-schema mapping.
Aliases default to table names; duplicate aliases fail. A base-table alias emits
a rename over a scan. A FROM subquery compiles recursively, requires AS alias,
and exposes only its projected result under that alias.

A qualified reference first resolves its alias, then its column. An unqualified
reference searches every scope entry, requiring exactly one candidate and
listing candidates on ambiguity. Star expands all columns in FROM/schema
order. Join output keeps both qualified columns even when short names match.
ON resolves only the entries already introduced by that point in the join
chain. SELECT, WHERE and grouping resolve against the complete FROM scope.

Comparisons require compatible scalar types. INT/VARCHAR never compare;
internal BIGINT/REAL aggregate results can compare with numeric literals.
SUM/AVG require INT input. COUNT accepts any column or *, while only COUNT
accepts *. Set operators require the same arity and positional types; differing
VARCHAR bounds widen to their maximum, keeping the left output column name.
Base-table name case and column case remain significant.

The query is aggregating when GROUP BY is present or the select list contains
an aggregate. Every bare selected column must be grouped. HAVING is checked
against grouping columns and aggregate outputs; WHERE/ON cannot contain
aggregates. Aggregate signatures are interned, so HAVING COUNT(*) and a selected
COUNT(*) share the same computed value. Missing HAVING aggregates are added to
the group node and dropped by the final projection.

Default aggregate names are lowercase function + underscore + qualified input
with dots replaced by underscores, or `star`: `count_star`, `avg_Emp_salary`.
AS replaces that name. Ordinary select aliases use the optional projection
`aliases` array, positionally aligned with source `columns`. Generated aggregate
names and output aliases are scalar result names, not unresolved base columns.

ORDER BY first resolves an output alias, then a FROM column. It can reference
a column omitted by SELECT. The logical plan keeps canonical project-then-sort
order. M4 lowers such a sort beneath that projection, translating any output
aliases back to their sources. It does not drop a required sort column before
execution. This is a physical lowering obligation, not front-end pushdown.

## Canonical translation and bags

The front end performs no predicate pushdown or join algorithm selection.
FROM creates scans/renames and left-to-right joins or crosses. WHERE becomes
one select. Grouping follows it, HAVING follows grouping, then project,
optional distinct, sort, limit; set operators combine complete blocks from
left to right. Both comma cross and explicit JOIN are preserved in this output.

Projection always retains duplicates. Only explicit DISTINCT and set union /
intersect / except remove them. Union_all concatenates bags. Grouping emits
one row per group. DISTINCT above grouping is omitted when the projection
retains every grouping key; otherwise projection can introduce duplicates, so
DISTINCT is retained for correctness (see SPEC_NOTES.md).

The fifteen required front-end cases are covered in `tests/test_project2.py`,
including structural checks for renames, expanded star, WHERE/HAVING placement,
set operator names, and comma versus ON plans. Query results are independently
compared with a test-only SQLite oracle; AVG is normalized to four decimals as
required by this assignment rather than the oracle's native precision.

## Bonus 1 compatibility

The original source is separated into RATree, RALexer, RAParser, RAOperators,
and an I/O-only RA CLI. `RAParser.parseCondition` is independently callable;
AST nodes round-trip JSON without printing or reading files.
`RAOperators.evaluateBags` accepts a source callback and retains projected
duplicates; the old evaluate method/CLI retains original set behavior so all
original cases remain a meaningful regression suite. `RATree.toLogicalPlan`
adapts the old algebra into the same plan contract used by SQL. New modules
share the SQL-capable `Syntax.Cond` API, extending the same hand-written
precedence/evaluation approach for <> and SQL name/aggregate resolution.

## Sources and design consequences

1. Nystrom, *Crafting Interpreters* (2021), scanning and recursive descent:
   separate tokenization, syntax and binding; preserve source positions for
   first-error diagnostics rather than interleaving catalog access in parsing.
2. Ramakrishnan and Gehrke, chs. 4–5: translate SQL bags explicitly, keeping
   duplicate elimination separate from projection.
3. The assignment's M3 lexical/translation specification: use its equal
   precedence for all set operators rather than PostgreSQL's INTERSECT binding.

The old grammar is retained as GRAMMAR.md; SQL's complete grammar is separate.
