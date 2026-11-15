#!/usr/bin/env python3
"""Render Markdown reports from measured CSV/JSON files, never invent results."""
import csv
import json
from collections import defaultdict
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
D=ROOT/'measurements'


def read(name):
    with (D/name).open() as f:return list(csv.DictReader(f))


def table(rows, columns):
    header='| '+' | '.join(label for key,label in columns)+' |\n'
    header+='| '+' | '.join('---' for _ in columns)+' |\n'
    return header+''.join('| '+' | '.join(str(row[key]).replace('|','/') for key,label in columns)+' |\n' for row in rows)+'\n'


def main():
    s='# M1 report — measured local synthetic data\n\nThese are reproducible local experiments, not the missing instructor traces.\n\nThe overview describes three published traces plus two hidden traces; M1 describes five published plus two hidden. No instructor trace files were attached. The five inputs and policy tables below are explicitly synthetic, with saved files and SHA-256 hashes in `measurements/synthetic_traces/` and `measurements/trace_provenance.json`. Official trace results remain pending. Run only the actual instructor files available to you using `tools/run_traces.py`; do not fill missing official results with generated tests. See `TRACE_STATUS.txt`.\n\nRun `make benchmark` to reproduce. Java I/O counters count physical disk-manager calls.\n\n## Page capacity\n\n'
    s+=table(read('m1_capacity.csv'),[('schema','Schema'),('record_bytes','Record bytes'),('computed','Computed records/page'),('measured','Measured')])
    s+='All three capacities agree. INTs uses 12-byte records; Short uses the specified 13-byte `(42,bob,7)` encoding; Long uses a full 200-byte VARCHAR. A declared VARCHAR maximum alone does not determine capacity unless actual byte lengths are also given.\n\n## Replacement policies\n\n'
    rows=read('m1_policies.csv')
    for policy in ['lru','clock']:
        s+='### '+policy.upper()+'\n\n'
        r=[dict(x,hit_rate=f"{float(x['hit_rate']):.4f}") for x in rows if x['policy']==policy]
        s+=table(r,[('trace','Synthetic trace'),('frames','B'),('hits','Hits'),('misses','Misses'),('hit_rate','Hit rate')])
    s+='The sequential trace is exactly IDs 0–79 repeated ten times. At B=64, LRU has zero hits: every page has been displaced before the next cycle reaches it. CLOCK also cannot rescue this cyclic working set at that capacity.\n\nI would ship CLOCK as the low-maintenance baseline for this teaching engine, while documenting that neither policy is scan resistant. A production choice would require a scan-resistant policy and a workload broader than these five synthetic traces. `hotset` and `uniform200` use Python RNG seed 3005; `cycle6` and `alternating` are defined in the harness.\n\n## 500-page scan\n\n'
    s+=table(read('m1_scan.csv'),[('frames','B'),('rows','Rows'),('data_pages','Data pages'),('page_reads','Measured reads'),('max_pinned','Peak pins')])
    s+='The constant 502 reads include 500 data pages, one heap directory and one catalog page. Repeated fetches of a resident data page are hits, not extra disk reads. Scans therefore preserve their cost across these budgets without materializing the table.\n\n## Sources and consequences\n\nRamakrishnan and Gehrke, ch. 9, supplies the slotted-page capacity and scan baselines. O’Neil et al., SIGMOD 1993 (LRU-K), motivates checking sequential flooding rather than extrapolating a hot-set hit rate. The module document fixes exact byte offsets and CLOCK behavior.\n'
    (ROOT/'REPORT_M1.md').write_text(s)
    s='# M2 report — measured local synthetic data\n\nReproduce with `make benchmark`; raw CSVs are in `measurements/`. Every table entry is an actual run except the explicitly labeled textbook formula. Input records have an INT key and a full 200-byte VARCHAR (206 record bytes, 19 records/data page). Output is counted without collecting it.\n\n## Joins: formula versus measured I/O\n\n'
    joins=read('m2_joins.csv')
    s+=table(joins,[('rows_per_table','Rows/input'),('pages_per_table','Pages/input'),('frames','B'),('algorithm','Algorithm'),('formula_io','Ideal I/O'),('page_reads','Reads'),('page_writes','Writes'),('comparisons','Comparisons'),('result_rows','Output')])
    s+='BNL comparison counts are exactly the square of the input row count for all budgets. Its common path has zero temporary writes and restarts the streaming inner. Directory traffic and decoded-row charges make measured reads larger than the packed-page formula.\n\nSort-merge includes sequential sort scheduling, phase spools, and spilled duplicate runs. Hash join partitions into B-1 files; small partitions round up to whole pages, so a large B can actually increase its I/O on tiny inputs. At B=4, 9-page build partitions overflow the decoded-row budget and use BNL fallback. The ideal 3(M+N) formula assumes fitting partitions, no page fragmentation and no overflow; those assumptions demonstrably fail here. Cache hits and discarded dirty scratch pages can also reduce disk calls.\n\n## Sort passes and memory\n\n'
    s+=table(read('m2_sort.csv'),[('input_pages','N'),('frames','B'),('textbook_passes','Ideal passes'),('actual_passes','Actual passes'),('initial_runs','Initial runs'),('page_reads','Reads'),('page_writes','Writes'),('peak_frames','Peak frames')])
    s+='At N=80,B=4 the input is twenty times the budget. It completes at a peak of four accounted frames. Actual runs use B-2 pages of charged packed records and merges use pinned packed input pages while reserving parent/I/O space; they are intentionally smaller than ideal packed B-page runs. The final merge streams. Untouched leftover runs are carried rather than rewritten. `DESIGN_M2.md` states this allocation policy; the pass count is measured from the implementation, not replaced with the ideal logarithm.\n\n## Crossover\n\n'
    groups=defaultdict(list)
    for r in joins:groups[(int(r['rows_per_table']),int(r['frames']))].append(r)
    winners=[]
    for key,rs in sorted(groups.items()):
        best=min(rs,key=lambda r:int(r['total_io']))
        winners.append(dict(rows=key[0],frames=key[1],winner=best['algorithm'],io=best['total_io']))
    s+=table(winners,[('rows','Rows/input'),('frames','B'),('winner','Measured winner'),('io','I/O')])
    transitions=[]
    for size in sorted({r['rows'] for r in winners}):
        samples=[r for r in winners if r['rows']==size]
        for before,after in zip(samples,samples[1:]):
            if before['winner']!=after['winner']:
                transitions.append(f"For {size} rows/input, the measured winner changes from {before['winner']} to {after['winner']} between B={before['frames']} and B={after['frames']}.")
    samples=[r for r in winners if r['frames']==4]
    for before,after in zip(samples,samples[1:]):
        if before['winner']!=after['winner']:
            transitions.append(f"At fixed B=4, the measured winner changes from {before['winner']} to {after['winner']} between {before['rows']} and {after['rows']} rows/input.")
    s+=(' '.join(transitions) if transitions else 'No change in the cheapest algorithm was observed within these sampled budgets and relation sizes.')
    s+=' No exact crossover between unsampled points is claimed. BNL becomes cheaper when its outer fits in fewer charged blocks.\n\n![Join I/O versus frames and size](measurements/m2_crossover.png)\n\n## Forty-percent skew\n\n'
    s+=table(read('m2_skew.csv'),[('distribution','Distribution'),('result_rows','Output rows'),('left_partition_pages','Left pages'),('right_partition_pages','Right pages'),('overflow_partitions','Fallback partitions'),('total_io','I/O')])
    s+='Forty percent of both skew inputs use key zero. Both experiments overflow at this tight budget, but skew concentrates pages and greatly increases output multiplicity. More output does not force more page writes because output is streamed; partition/block packing and cache effects explain why I/O need not increase with output rows. CPU/predicate comparisons do increase. No duplicate run is assumed to fit RAM.\n\n## Sources and consequences\n\nGraefe, Volcano, TKDE 1994, motivates the pull/close ownership model. Shapiro, TODS 1986, motivates partition-overflow handling. The module’s external-sort and BNL equations are ideal baselines; the measured gaps above identify which assumptions this conservative implementation relaxes.\n'
    (ROOT/'REPORT_M2.md').write_text(s)
    summary=json.loads((D/'summary.json').read_text())
    s='# M4 report — measured local synthetic workload\n\nThe twenty queries and their generated input are reproducible with `make benchmark`. These are **not** the missing instructor dataset/queries. The optimized and written-order BNL baseline runs agree on result row counts; the regression suite separately checks full result bags. `tools/run_workload.py` checks full bags for a supplied workload and can compare against PostgreSQL.\n\n## Cardinality estimates\n\n'
    s+=f"There are {summary['nodes_with_finite_q_error']} finite per-node q-errors, median {summary['median_q_error']}, worst {summary['worst_finite_q_error']}, with {summary['infinite_q_errors']} infinite errors. The full per-node table is `measurements/m4_estimates.csv`. Q-error is max(estimate/actual, actual/estimate); zero versus nonzero is infinity, both zero is one. The specified minimum-one estimate can itself cause infinite error for an empty result.\n\n"
    worst=sorted(read('m4_estimates.csv'),key=lambda r:float(r['q_error']) if r['q_error']!='infinity' else float('inf'),reverse=True)[:12]
    s+=table(worst,[('query','Query'),('path','Node'),('operator','Operator'),('estimated','Estimated'),('actual','Actual outputs'),('q_error','Q-error')])
    s+='Counters count tuples actually returned. Short-circuit LIMIT can prevent a descendant from reaching its full relation cardinality, and a restarted BNL input can return tuples multiple times; these are work-count effects as well as estimation error. Interpret such nodes with their physical context, not as proof of a histogram defect.\n\n## Does optimization pay?\n\n'
    benefits=read('m4_benefits.csv');s+=table(benefits,[('query','Query'),('result_rows','Rows'),('optimized_io','Optimized I/O'),('baseline_io','Baseline I/O'),('baseline_over_optimized','Baseline / optimized')])
    ratios=[float(x['baseline_over_optimized']) for x in benefits]
    s+=f"Observed ratio range: {min(ratios):.4f}–{max(ratios):.4f}. Values below one mean the chosen optimized plan lost. Optimizer success is measured here, not assumed from its lower estimated cost.\n\n## Rule ablation\n\n"
    groups=defaultdict(lambda:[0,0])
    for r in read('m4_ablations.csv'):
        x=groups[int(r['rule_disabled'])];x[0]+=int(r['io_with']);x[1]+=int(r['io_without'])
    rows=[dict(rule=k,with_io=v[0],without_io=v[1],delta=v[1]-v[0]) for k,v in sorted(groups.items())]
    s+=table(rows,[('rule','Disabled rule'),('with_io','I/O with all rules'),('without_io','I/O without this rule'),('delta','Without minus with')])
    s+='Splitting/pushdown/cross-to-join avoid expensive Cartesian intermediates in the comma-join queries. A rule with zero delta is not automatically useless: this small workload may expose no extra physical page I/O after caching or another equivalent rewrite. Projection can change both materialized widths and algorithm choice; the measured effect must include both.\n\n## Correlation and an actually worse physical choice\n\n'
    corr=json.loads((D/'m4_correlation.json').read_text())
    if 'query' in corr:
        s+='Reproduce separately with `python3 tools/correlation_experiment.py --output measurements`.\n\n```sql\n'+corr['query']+';\n```\n\n'
        chosen_run=[r for r in read('m4_correlation.csv') if r['chosen']=='True' and int(r['frames'])==corr['frames']][-1]
        threshold=int(chosen_run['threshold']); marginal=threshold/100
        estimated=int(chosen_run['estimated_filtered_rows']); actual=int(chosen_run['actual_filtered_rows'])
        s+=f"At B={corr['frames']}, a=b exactly in the 1,000-row Correlated table. Each marginal predicate `<{threshold}` keeps {marginal:g}; multiplying them predicts {estimated} rows, while the conjunction actually keeps {actual} (q-error {actual/estimated:.4f}). Exact marginal histograms cannot represent this dependence.\n\n"
        s+=table([dict(algorithm=k,io=v,chosen=k==corr['chosen']) for k,v in corr['io'].items()],[('algorithm','Algorithm'),('io','Measured I/O'),('chosen','Chosen')])
        s+=f"The chosen {corr['chosen']} uses {corr['io'][corr['chosen']]/corr['io'][corr['measured_better']]:.4f} times the I/O of {corr['measured_better']}. The alternatives retain the same pushdowns/projections. Raw runs and the chosen estimated plan are in `m4_correlation.csv` and `m4_correlation_plan.json`. This establishes a bad measured algorithm choice; the whole loss is not attributed to independence alone because hash overflow and the idealized cost model also contribute. A functional dependency a→b, a multicolumn histogram, or joint most-common-value statistics would repair the conjunction estimate; an overflow-aware calibrated cost model is also needed.\n\n"
    else:s+='The local search did not find a slower chosen algorithm; no counterexample is invented. See the recorded search results.\n\n'
    s+='## Full four-table DP table\n\n'
    def label(p):
        if isinstance(p,str):return p
        op=p['op']
        if op=='seqscan':return p['table']
        if 'left' in p:return '('+label(p['left'])+' '+op+' '+label(p['right'])+')'
        return label(p['child'])
    dp=json.loads((D/'m4_dp_four_tables.json').read_text())
    s+=table([dict(subset=r['subset'],cost=r['cost'],plan=label(r['plan'])) for r in dp],[('subset','Leaf subset'),('cost','Best cost'),('plan','Best plan')])
    s+='Leaf order is Emp, Dept, Other, Tiny. All 15 nonempty subsets are printed; disconnected subsets are explicitly skipped in this connected join graph. The unabridged winning plan for every subset is in the JSON file.\n\n## Sources and consequences\n\nSelinger et al., SIGMOD 1979, motivates subset DP and makes every considered final-right-relation split inspectable. Leis et al., PVLDB 2015, motivates per-node q-error and checking physical alternatives rather than explaining away a bad plan. The M4 handout supplies the required independence formulas and ideal I/O model.\n\nThe instructor workload and PostgreSQL reference run remain pending until their data/connection are supplied. These local results are not substituted for those required external experiments.\n'
    (ROOT/'REPORT_M4.md').write_text(s)

if __name__=='__main__':main()
