# M3 validation report

All fifteen specified front-end cases are exercised in `tests/test_project2.py`:
self joins; shared names under star; ambiguity; UNION versus ALL; WHERE/HAVING
placement; non-grouped columns; aggregate in WHERE; FROM subquery; hidden ORDER
BY column; type mismatch; unknown table/column; duplicate alias; global COUNT
on empty input; incompatible UNION; four-table comma/ON chains.

Structural checks inspect JSON node names and clause placement. End-to-end
checks compare result **bags** with a separate SQLite oracle used only by tests.
The oracle's AVG output is rounded to the assignment's four decimal places.
Additional checks cover strings containing separators, comments before EXPLAIN,
case rules, scalar aliases, aggregate comparisons, and widening VARCHAR bounds
in set output. Malformed input produces a positioned error without a stack
trace. These tests supplement, rather than replace, the instructor's unknown
compile files and structural comparison.

The original 35 Bonus 1 regressions remain unchanged. A direct library check
round-trips every original RA node kind, independently parses conditions, and
checks bag projection through a callback data source. The old CLI's set-based
projection remains a compatibility mode; SQL does not invoke it.

Sources: Nystrom, *Crafting Interpreters*, informs the scanner/parser/binder
separation and first-error positions. Ramakrishnan and Gehrke, chs. 4–5, informs
bag-preserving projection and explicit distinct nodes. Both consequences are
covered by executable checks, not just described in prose.
