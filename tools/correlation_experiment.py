#!/usr/bin/env python3
"""Local counterexample search. Reports actual measurements, including no hit.
The optimizer knows the exact marginals of a and b; a=b invalidates its
independence estimate. Forced alternatives keep the same filters/projections.
"""
import argparse
import collections
import copy
import json
import tempfile
from pathlib import Path
from project2_benchmark import command, save, ROOT


def force(p,algorithm):
    p=copy.deepcopy(p)
    if p.get('op') in {'hash_join','nested_loop_join','sort_merge_join'}:p['op']=algorithm
    for key in ['child','left','right']:
        if key in p:p[key]=force(p[key],algorithm)
    return p


def main():
    ap=argparse.ArgumentParser();ap.add_argument('--output',default='measurements');a=ap.parse_args()
    out=Path(a.output);out.mkdir(parents=True,exist_ok=True)
    rows=[];counterexample=None
    with tempfile.TemporaryDirectory(dir=ROOT) as td:
        td=Path(td);db=td/'db';file=td/'data.csv';logical=td/'logical.json';physical=td/'physical.json'
        for name in ['Correlated','Partner']:
            schema='id:INT,a:INT,b:INT,pad:VARCHAR(200)' if name=='Correlated' else 'id:INT,pad:VARCHAR(200)'
            command('storage','create-table','--db',db,'--name',name,'--schema',schema)
            if name=='Correlated':file.write_text(''.join(f'{i},{i%100},{i%100},{"x"*200}\n' for i in range(1000)))
            else:file.write_text(''.join(f'{i},{"y"*200}\n' for i in range(800)))
            command('storage','load','--db',db,'--table',name,'--file',file)
            command('opt','analyze','--db',db,'--table',name,'--buckets',20,'--frames',4)
        for frames in [4,8,16,32]:
            for threshold in [20,10,40,60,80]:
                q=f'SELECT Correlated.id, Correlated.pad, Partner.pad AS other FROM Correlated JOIN Partner ON Correlated.id = Partner.id WHERE Correlated.a < {threshold} AND Correlated.b < {threshold}'
                logical.write_text(json.dumps(command('sql','compile','--db',db,'--query',q)[0]))
                plan=command('opt','plan','--db',db,'--logical',logical,'--frames',frames,'--json')[0]
                def join(p):
                    if p.get('op') in {'hash_join','nested_loop_join','sort_merge_join'}:return p['op']
                    for k in ['child','left','right']:
                        if k in p:
                            r=join(p[k])
                            if r:return r
                chosen=join(plan);costs={};counts=set()
                for algorithm in ['nested_loop_join','hash_join','sort_merge_join']:
                    physical.write_text(json.dumps(force(plan,algorithm)))
                    r=command('exec','run','--db',db,'--plan',physical,'--frames',frames,'--json','--count-only')[0]
                    costs[algorithm]=r['totals']['page_reads']+r['totals']['page_writes'];counts.add(r['row_count'])
                    rows.append(dict(frames=frames,threshold=threshold,algorithm=algorithm,chosen=algorithm==chosen,estimated_filtered_rows=max(1,__import__('math').ceil(1000*(threshold/100)**2)),actual_filtered_rows=10*threshold,result_rows=r['row_count'],total_io=costs[algorithm]))
                if len(counts)!=1:raise AssertionError('alternative row counts differ')
                best=min(costs,key=costs.get)
                if costs[best]<costs[chosen]:
                    counterexample=dict(query=q,frames=frames,chosen=chosen,measured_better=best,io=costs,explanation='Exact single-column histograms do not record that a=b. The conjunction estimator multiplies two identical marginal probabilities. Alternatives retain identical pushdowns; measured costs also include spool and overflow overhead omitted by the textbook cost model. The experiment exposes both limitations; it does not attribute the entire I/O gap to independence alone.')
                    (out/'m4_correlation_plan.json').write_text(json.dumps(plan,indent=2)+'\n')
                    break
            if counterexample:break
    save(out/'m4_correlation.csv',rows)
    (out/'m4_correlation.json').write_text(json.dumps(counterexample or {'counterexample_found':False,'note':'No slower chosen algorithm was found in this search; estimation error alone is not evidence of a bad physical plan.'},indent=2)+'\n')
    print(json.dumps(counterexample,indent=2))

if __name__=='__main__':main()
