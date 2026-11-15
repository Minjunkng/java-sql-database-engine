#!/usr/bin/env python3
"""Reproduce local Project 2 measurements; never substitutes for instructor data.
All rows in the generated CSVs are measured, apart from explicitly named
formula/estimated columns. Java uses no database library. This harness uses
only Python's standard library; matplotlib is optional for report plots.
"""
import argparse
import csv
import hashlib
import json
import math
import random
import subprocess
import tempfile
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]


def command(*args):
    p=subprocess.run(["sh",str(ROOT/"tools/db.sh"),*map(str,args)],cwd=ROOT,text=True,capture_output=True)
    if p.returncode:raise RuntimeError(f"{args}\n{p.stderr}")
    return [json.loads(x) for x in p.stdout.splitlines() if x.strip()]


def save(path,rows):
    if not rows:return
    with path.open("w",newline="") as f:
        w=csv.DictWriter(f,fieldnames=list(rows[0]));w.writeheader();w.writerows(rows)


def sortcost(n,b):
    runs=math.ceil(n/b);p=1
    while runs>1:runs=math.ceil(runs/(b-1));p+=1
    return 2*n*(p-1)+n,p


def main():
    ap=argparse.ArgumentParser();ap.add_argument("--output",default="measurements");ap.add_argument("--quick",action="store_true");args=ap.parse_args()
    out=Path(args.output).resolve();out.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT) as folder:
        work=Path(folder);db=work/"db";plan=work/"plan.json";data=work/"rows.csv"
        def sql(q,frames=4,*extra):return command("database","--db",db,"--frames",frames,"--query",q,"--count-only",*extra)
        def create(name,schema):command("storage","create-table","--db",db,"--name",name,"--schema",schema)
        def load(name,rows):data.write_text("".join(rows));command("storage","load","--db",db,"--table",name,"--file",data)
        def execute(p,b):plan.write_text(json.dumps(p));return command("exec","run","--db",db,"--plan",plan,"--frames",b,"--json","--count-only")[0]
        capacities=[]
        for name,schema,row,length in [("Ints","a:INT,b:INT,c:INT","1,2,3\n",12),("Short","a:INT,b:VARCHAR(5),c:INT","42,bob,7\n",13),("Long","a:INT,b:VARCHAR(200)","1,"+"x"*200+"\n",206)]:
            expected=4088//(length+4);create(name,schema);load(name,[row]*(expected+1));layout=command("storage","layout","--db",db,"--table",name,"--page",1)[0]
            capacities.append(dict(schema=name,record_bytes=length,computed=expected,measured=layout["slot_count"]))
        save(out/"m1_capacity.csv",capacities)
        rng=random.Random(3005)
        traces={"cycle6":[i%6 for i in range(1200)],"hotset":[rng.randrange(16) if rng.random()<.9 else rng.randrange(200) for _ in range(1200)],"sequential80x10":list(range(80))*10,"uniform200":[rng.randrange(200) for _ in range(1200)],"alternating":[(i%20 if i%2 else 100+i%80) for i in range(1200)]}
        policy=[]
        trace_dir=out/"synthetic_traces";trace_dir.mkdir(exist_ok=True)
        provenance=[]
        for name,trace in traces.items():
            path=trace_dir/(name+".txt");payload="".join(str(i)+"\n" for i in trace).encode("ascii");path.write_bytes(payload)
            digest=hashlib.sha256(payload).hexdigest()
            provenance.append(dict(name=name,path="synthetic_traces/"+path.name,sha256=digest,page_requests=len(trace),source="synthetic"))
            for b in [4,16,64,256]:
                for p in ["lru","clock"]:
                    r=command("storage","trace","--db",db,"--file",path,"--frames",b,"--policy",p,"--json")[0]
                    policy.append(dict(trace=name,declared_source="synthetic",sha256=digest,frames=b,policy=p,hits=r["hits"],misses=r["misses"],hit_rate=r["hits"]/(r["hits"]+r["misses"])))
        save(out/"m1_policies.csv",policy)
        (out/"trace_provenance.json").write_text(json.dumps(dict(
            overview_counts=dict(published=3,hidden=2),module_1_counts=dict(published=5,hidden=2),
            bundled_instructor_trace_files=[],instructor_trace_results="pending: instructor trace files were not attached",
            seed=3005,synthetic_traces=provenance),indent=2)+"\n")
        create("Scan500","a:INT,b:VARCHAR(200)");load("Scan500",["1,"+"x"*200+"\n"]*(500*19));scans=[]
        for b in [2,8,64]:
            r=command("storage","scan","--db",db,"--table","Scan500","--frames",b,"--json")[0]
            scans.append(dict(frames=b,rows=len(r["rows"]),data_pages=500,page_reads=r["stats"]["reads"],max_pinned=r["memory"]["peak_pinned"]))
        save(out/"m1_scan.csv",scans)
        joins=[];skew=[]
        for size in ([40,160] if args.quick else [40,160,500]):
            for name in [f"L{size}",f"R{size}"]:
                create(name,"k:INT,pad:VARCHAR(200)");load(name,[f"{i},{'x'*200}\n" for i in range(size)])
            m=math.ceil(size/19)
            for b in [4,16,64,256]:
                for algo in ["nested_loop_join","sort_merge_join","hash_join"]:
                    p={"op":algo,"condition":f"L{size}.k = R{size}.k","left":{"op":"seqscan","table":f"L{size}"},"right":{"op":"seqscan","table":f"R{size}"}}
                    r=execute(p,b);t=r["totals"];formula=m+math.ceil(m/(b-2))*m if algo=="nested_loop_join" else 6*m if algo=="hash_join" else 2*sortcost(m,b)[0]+2*m
                    joins.append(dict(rows_per_table=size,pages_per_table=m,frames=b,algorithm=algo,formula_io=formula,page_reads=t["page_reads"],page_writes=t["page_writes"],total_io=t["page_reads"]+t["page_writes"],comparisons=t["comparisons"],result_rows=r["row_count"],peak_frames=r["memory"]["peak_frames"]))
        save(out/"m2_joins.csv",joins)
        sorts=[]
        for n,b in [(8,4),(32,4),(80,4),(32,8),(80,16),(80,32)]:
            name=f"Sort{n}_{b}";create(name,"k:INT,pad:VARCHAR(200)");load(name,[f"{i},{'x'*200}\n" for i in range(n*19-1,-1,-1)])
            r=execute({"op":"sort","keys":[[name+".k","asc"]],"child":{"op":"seqscan","table":name}},b)
            node=next(x for x in r["operators"] if x["op"]=="sort")
            sorts.append(dict(input_pages=n,frames=b,textbook_passes=sortcost(n,b)[1],actual_passes=node["details"]["actual_passes"],initial_runs=node["details"]["initial_runs"],page_reads=r["totals"]["page_reads"],page_writes=r["totals"]["page_writes"],peak_frames=r["memory"]["peak_frames"]))
        save(out/"m2_sort.csv",sorts)
        for distribution in ["uniform","skew40"]:
            for side in ["A","B"]:
                name=distribution+side;create(name,"k:INT,pad:VARCHAR(200)");load(name,[f"{0 if distribution=='skew40' and i<200 else i},{'x'*200}\n" for i in range(500)])
            a,b=distribution+"A",distribution+"B";p={"op":"hash_join","condition":a+".k = "+b+".k","left":{"op":"seqscan","table":a},"right":{"op":"seqscan","table":b}}
            r=execute(p,4);d=r["operators"][0]["details"]
            skew.append(dict(distribution=distribution,frames=4,result_rows=r["row_count"],overflow_partitions=d.get("overflow_partitions",0),left_partition_pages=json.dumps(d["partition_pages_left"]),right_partition_pages=json.dumps(d["partition_pages_right"]),total_io=r["totals"]["page_reads"]+r["totals"]["page_writes"]))
        save(out/"m2_skew.csv",skew)
        # Correlated a and b, plus an independent key. Local workload, not the
        # withheld instructor workload. Analyze exactly, then compare baselines.
        create("Emp","id:INT,dept:INT,a:INT,b:INT,pad:VARCHAR(200)")
        load("Emp",[f"{i},{i%10},{i%100},{i%100},{'x'*120}\n" for i in range(600)])
        create("Dept","id:INT,title:VARCHAR(20)");load("Dept",[f"{i},d{i}\n" for i in range(10)])
        create("Other","id:INT,value:INT");load("Other",[f"{i},{i*2}\n" for i in range(30)])
        create("Tiny","id:INT");load("Tiny",[f"{i}\n" for i in range(4)])
        for name in ["Emp","Dept","Other","Tiny"]:command("opt","analyze","--db",db,"--table",name,"--frames",4,"--buckets",20)
        queries=[f"SELECT Emp.id, Dept.title FROM Emp, Dept WHERE Emp.dept = Dept.id AND Emp.a < {v}" for v in [5,10,20,40,80]]
        queries += [f"SELECT id FROM Emp WHERE a < {v} AND b < {v}" for v in [5,10,20,40,80]]
        queries += ["SELECT dept, COUNT(*) AS n FROM Emp GROUP BY dept", "SELECT DISTINCT dept FROM Emp", "SELECT id FROM Emp ORDER BY a DESC LIMIT 8", "SELECT e.id, d.title FROM Emp e JOIN Dept d ON e.dept = d.id WHERE e.a > 60", "SELECT t.dept FROM (SELECT dept, COUNT(*) AS n FROM Emp GROUP BY dept) AS t WHERE t.n > 20", "SELECT id FROM Dept UNION SELECT id FROM Other", "SELECT id FROM Dept UNION ALL SELECT id FROM Other", "SELECT Emp.id FROM Emp JOIN Other ON Emp.id = Other.id", "SELECT Emp.id FROM Emp, Dept, Other WHERE Emp.dept = Dept.id AND Emp.id = Other.id", "SELECT Emp.id FROM Emp, Dept, Other, Tiny WHERE Emp.dept = Dept.id AND Emp.id = Other.id AND Other.id = Tiny.id"]
        (out/"workload.sql").write_text(";\n".join(queries)+";\n")
        estimates=[];benefits=[];ablations=[];quality=[]
        for i,q in enumerate(queries,1):
            optimized=sql("EXPLAIN ANALYZE "+q)[0];base=sql(q,4,"--no-opt")[0]
            def io(r):return r["totals"]["page_reads"]+r["totals"]["page_writes"]
            benefits.append(dict(query=i,optimized_io=io(optimized),baseline_io=io(base),baseline_over_optimized=round(io(base)/max(1,io(optimized)),6),result_rows=optimized["row_count"]))
            if optimized["row_count"]!=base["row_count"]:raise AssertionError("baseline correctness "+q)
            for node in optimized["operators"]:
                if node["estimated_rows"] is not None:
                    estimates.append(dict(query=i,path=node["path"],operator=node["op"],estimated=node["estimated_rows"],actual=node["actual_rows"],q_error=node.get("q_error")))
                    if isinstance(node.get("q_error"),(int,float)):quality.append(node["q_error"])
            for rule in range(1,8):
                r=sql(q,4,"--disable-rule",rule)[0]
                ablations.append(dict(query=i,rule_disabled=rule,io_with=io(optimized),io_without=io(r)))
        save(out/"m4_estimates.csv",estimates);save(out/"m4_benefits.csv",benefits);save(out/"m4_ablations.csv",ablations)
        logical=command("sql","compile","--db",db,"--query",queries[-1],"--json")[0];plan.write_text(json.dumps(logical))
        dp=command("opt","dp-table","--db",db,"--logical",plan,"--frames",4)[0]
        (out/"m4_dp_four_tables.json").write_text(json.dumps(dp,indent=2)+"\n")
        quality.sort();summary={"workload":"deterministic local synthetic workload; instructor files not supplied","queries":len(queries),"nodes_with_finite_q_error":len(quality),"median_q_error":quality[len(quality)//2],"worst_finite_q_error":max(quality),"infinite_q_errors":sum(x["q_error"]=="infinity" for x in estimates),"all_peak_frames_within_budget":all(r["peak_frames"]<=r["frames"] for r in joins+sorts)}
        (out/"summary.json").write_text(json.dumps(summary,indent=2)+"\n")
        try:
            import matplotlib
            matplotlib.use("Agg")
            import matplotlib.pyplot as plt
            fig,ax=plt.subplots(1,2,figsize=(10,4))
            maxrows=max(x["rows_per_table"] for x in joins)
            for algo in ["nested_loop_join","sort_merge_join","hash_join"]:
                r=[x for x in joins if x["rows_per_table"]==maxrows and x["algorithm"]==algo]
                ax[0].plot([x["frames"] for x in r],[x["total_io"] for x in r],marker="o",label=algo)
                r=[x for x in joins if x["frames"]==4 and x["algorithm"]==algo]
                ax[1].plot([x["rows_per_table"] for x in r],[x["total_io"] for x in r],marker="o",label=algo)
            ax[0].set_xscale("log",base=4);ax[0].set_xlabel("Frames");ax[1].set_xlabel("Rows per input")
            for a in ax:a.set_ylabel("Measured page reads + writes");a.grid(alpha=.2)
            ax[0].legend(fontsize=7);fig.tight_layout();fig.savefig(out/"m2_crossover.png",dpi=150);plt.close(fig)
        except ImportError:pass
        print(json.dumps(summary,indent=2))

if __name__=="__main__":main()
