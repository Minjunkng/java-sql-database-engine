# Specification notes and explicit choices

The module documents control over the overview. Instructor clarification is
still authoritative; this file records conflicts instead of hiding them.

* A data page has 4088 bytes after its header, but an inserted record also needs
  a four-byte slot. Thus 4084 is the largest physically insertable first record.
  The statement “record longer than 4088 cannot be stored” does not imply that
  lengths 4085–4088 can fit in the specified layout. They are rejected.
* In the M4 DP example, the alternative with a 40-page outer, 100-page inner
  and B=32 costs `410 + 40 + ceil(40/30)*100 = 650`, rather than the printed
  550. The selected 530 alternative remains cheaper. Costs are computed with
  the formula, not a special case returning the erroneous number.
* M3 says DISTINCT above grouping is redundant. It is redundant if all grouping
  keys survive projection. `SELECT DISTINCT COUNT(*) ... GROUP BY dept` can
  produce duplicate counts from different groups; DISTINCT must remain when
  keys have been discarded. The translator implements that condition.
* The canonical M3 project-before-sort tree omits an unselected ORDER BY column.
  M4 lowers this sort beneath the projection, preserving the selected output
  schema and alias meanings. The front-end plan retains canonical clause order.
* M3 sections 2 and 5 apply set operators between complete SELECT blocks.
  ORDER BY and LIMIT on the final block therefore affect that block, rather
  than the compound result. This differs from PostgreSQL's compound-query
  syntax but follows the module's explicit grammar and canonical clause order.
* M4's explain sketch labels a filter's own cost as zero, while its DP example
  adds a prior join's cumulative production cost. This implementation keeps
  `est_cost` cumulative and adds a scan-pipeline correction when a join's
  output-page terms would otherwise omit the pages needed to produce a
  filtered/projected input. The published primitive join formulas are unchanged.
* M2's sort formula assumes packed B-page runs and B-1 input buffers. This Java
  implementation uses packed retained records with explicit bookkeeping and
  reserves parent/I/O space, so its effective run/fan-in capacities differ.
  Merge heads stay in counted, pinned pages rather than decoded arrays.
  Measured passes/I/O are
  included explicitly. This is a performance difference from the packed-page
  textbook algorithm, not evidence that N pages fit in RAM.
* Blocking plans at B=4 are scheduled with counted temporary spools at phase
  boundaries. The common BNL case remains pipelined; complex blocking subtrees
  pay extra materialization I/O. The ideal cost model does not model all these
  boundaries, so a chosen plan need not be the measured cheapest plan.
* The overview says six weeks near its title but lists ten weeks in checkpoints.
  It describes three published traces plus two hidden, whereas M1 describes five
  published plus two hidden. No instructor trace files were attached. The five
  bundled inputs are synthetic tests with recorded hashes; they do not fill the
  missing official results. Run the actual files available, whether three or
  five, and leave hidden/unprovided results pending. See TRACE_STATUS.txt.
* This ZIP cannot establish completion of the prerequisite's submission,
  instructor-specific hidden tests, oral checks, GitHub tags, or OpenStack
  PostgreSQL comparison. It supplies runnable code and a workload comparison
  runner; actual instructor datasets and a reference connection are required.
