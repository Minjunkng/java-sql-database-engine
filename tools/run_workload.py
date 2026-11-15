#!/usr/bin/env python3
"""Measure supplied SELECT queries against an already loaded database.
Use --postgres DSN to compare full result bags with a PostgreSQL reference.
No PostgreSQL credentials or server are bundled. psql must be on PATH.
"""
import argparse
import collections
import csv
import json
import io
from decimal import Decimal
import subprocess
from pathlib import Path
from project2_benchmark import command, save


def statements(s):
    start=0;quoted=False;comment=False;i=0
    while i<len(s):
        c=s[i]
        if comment:
            if c=='\n':comment=False
        elif not quoted and s[i:i+2]=='--':comment=True;i+=1
        elif c=="'":
            if quoted and s[i:i+2]=="''":i+=1
            else:quoted=not quoted
        elif c==';' and not quoted:
            yield s[start:i].strip();start=i+1
        i+=1
    if s[start:].strip():yield s[start:].strip()


def main():
    p=argparse.ArgumentParser();p.add_argument('--db',required=True);p.add_argument('--queries',required=True);p.add_argument('--frames',type=int,default=32);p.add_argument('--output',default='workload-results');p.add_argument('--postgres');a=p.parse_args()
    dest=Path(a.output);dest.mkdir(parents=True,exist_ok=True)
    results=[];estimates=[];ablations=[]
    for i,q in enumerate(statements(Path(a.queries).read_text()),1):
        args=('database','--db',a.db,'--frames',a.frames,'--query','EXPLAIN ANALYZE '+q)
        optimized=command(*args)[0]
        base=command('database','--db',a.db,'--frames',a.frames,'--query',q,'--no-opt')[0]
        def bag(rows):
            def scalar(v, col):
                if col[1] in {"INT", "BIGINT", "REAL"}:
                    n=Decimal(str(v))
                    if col[1]=="REAL":n=n.quantize(Decimal("0.0001"))
                    return n.normalize()
                return str(v)
            return collections.Counter(tuple(scalar(v,c) for v,c in zip(r,optimized['schema'])) for r in rows)
        if bag(optimized['rows'])!=bag(base['rows']):raise AssertionError(f'query {i}: optimized/baseline bag mismatch')
        correctness='baseline bag verified'
        if a.postgres:
            reference=f"COPY ({q}) TO STDOUT WITH (FORMAT CSV, FORCE_QUOTE *)"
            r=subprocess.run(['psql',a.postgres,'-X','-A','-t','-v','ON_ERROR_STOP=1','-c',reference],check=True,text=True,capture_output=True)
            rows=list(csv.reader(io.StringIO(r.stdout)))
            if any(len(r)!=len(optimized['schema']) for r in rows):raise AssertionError(f'query {i}: PostgreSQL column count differs')
            if bag(rows)!=bag(optimized['rows']):raise AssertionError(f'query {i}: PostgreSQL bag mismatch')
            correctness='PostgreSQL bag verified'
        def io(r):return r['totals']['page_reads']+r['totals']['page_writes']
        results.append(dict(query=i,result_rows=optimized['row_count'],page_reads=optimized['totals']['page_reads'],page_writes=optimized['totals']['page_writes'],wall_ms=optimized['wall_ms'],estimated_root=optimized['operators'][0]['estimated_rows'],actual_root=optimized['row_count'],baseline_io=io(base),optimized_io=io(optimized),baseline_over_optimized=io(base)/max(1,io(optimized)),correctness=correctness))
        for r in optimized['operators']:
            estimates.append(dict(query=i,path=r['path'],operator=r['op'],estimated=r['estimated_rows'],actual=r['actual_rows'],q_error=r.get('q_error')))
        for rule in range(1,8):
            r=command(*args,'--disable-rule',rule)[0]
            if bag(r['rows'])!=bag(optimized['rows']):raise AssertionError(f'query {i}: disabling rule {rule} changes bag')
            ablations.append(dict(query=i,rule=rule,io_with=io(optimized),io_without=io(r)))
        print(f'query {i}: {correctness}',flush=True)
    save(dest/'queries.csv',results);save(dest/'estimates.csv',estimates);save(dest/'ablations.csv',ablations)

if __name__=='__main__':main()
