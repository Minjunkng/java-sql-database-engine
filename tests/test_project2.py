"""Project 2 contracts, SQL semantics, spill paths and reference comparisons.
SQLite is used only as an independent test oracle, never by the Java system.
"""
import collections
import json
import random
import sqlite3
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def call(*args, ok=True):
    p = subprocess.run(["sh", str(ROOT / "tools/db.sh"), *map(str, args)],
                       cwd=ROOT, text=True, capture_output=True)
    if ok and p.returncode:
        raise AssertionError(f"{args}\n{p.stdout}\n{p.stderr}")
    return p


def bag(rows):
    return collections.Counter(tuple(round(v, 4) if isinstance(v, float) else v for v in r) for r in rows)


class DatabaseTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        subprocess.run(["make", "-s", "all"], cwd=ROOT, check=True)

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(dir=ROOT)
        self.path = Path(self.tmp.name)
        self.db = self.path / "db"
        self.oracle = sqlite3.connect(":memory:")
        script = """CREATE TABLE R (a INT, b INT, name VARCHAR(200));
        CREATE TABLE S (b INT, c INT);
        CREATE TABLE E (a INT, b INT);
        INSERT INTO R VALUES (1, 2, 'bob');
        INSERT INTO R VALUES (2, 2, 'amy');
        INSERT INTO R VALUES (2, 2, 'amy');
        INSERT INTO R VALUES (3, 3, 'zoe');
        INSERT INTO S VALUES (2, 8);
        INSERT INTO S VALUES (2, 9);
        INSERT INTO S VALUES (4, 10);"""
        self.sql(script)
        self.oracle.executescript(script)

    def tearDown(self):
        self.oracle.close()
        self.tmp.cleanup()

    def sql(self, text, frames=4, ok=True, extra=()):
        return call("database", "--db", self.db, "--frames", frames, "--query", text, *extra, ok=ok)

    def rows(self, text, **kwargs):
        return json.loads(self.sql(text, **kwargs).stdout)["rows"]

    def compile(self, text, ok=True):
        p = call("sql", "compile", "--db", self.db, "--query", text, "--json", ok=ok)
        return json.loads(p.stdout) if ok else p

    def runplan(self, plan, frames=4, count=False, ok=True):
        path = self.path / "plan.json"
        path.write_text(json.dumps(plan))
        p = call("exec", "run", "--db", self.db, "--plan", path, "--frames", frames,
                 "--json", *(["--count-only"] if count else []), ok=ok)
        if not ok:
            return p
        result = json.loads(p.stdout)
        self.assertEqual(result["memory"]["pinned_at_close"], 0)
        self.assertEqual(result["memory"]["working_bytes_at_close"], 0)
        self.assertLessEqual(result["memory"]["peak_frames"], frames)
        self.assertEqual(list(self.db.glob("tmp-*.db")), [])
        return result

    def assert_reference(self, text):
        self.assertEqual(bag(self.rows(text)), bag(self.oracle.execute(text).fetchall()), text)

    def test_storage_contracts(self):
        p = subprocess.run(["sh", "tools/java.sh", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                            "-cp", "build", "-d", "build", "tests/java/StorageChecks.java"],
                           cwd=ROOT, text=True, capture_output=True)
        self.assertEqual(p.returncode, 0, p.stderr)
        p = subprocess.run(["sh", "tools/java.sh", "-cp", "build", "db.StorageChecks", str(self.path / "direct")],
                           cwd=ROOT, text=True, capture_output=True)
        self.assertEqual(p.returncode, 0, p.stderr)

    def test_library_layers_and_json(self):
        p=subprocess.run(["sh","tools/java.sh","-m","jdk.compiler/com.sun.tools.javac.Main","-cp","build","-d","build","tests/java/LibraryChecks.java"],cwd=ROOT,text=True,capture_output=True)
        self.assertEqual(p.returncode,0,p.stderr)
        p=subprocess.run(["sh","tools/java.sh","-cp","build","LibraryChecks"],cwd=ROOT,text=True,capture_output=True)
        self.assertEqual(p.returncode,0,p.stderr)

    def test_histogram_edges_and_cost_formula(self):
        p=subprocess.run(["sh","tools/java.sh","-m","jdk.compiler/com.sun.tools.javac.Main","-cp","build","-d","build","tests/java/OptimizerChecks.java"],cwd=ROOT,text=True,capture_output=True)
        self.assertEqual(p.returncode,0,p.stderr)
        p=subprocess.run(["sh","tools/java.sh","-cp","build","db.OptimizerChecks",str(self.path/"stats")],cwd=ROOT,text=True,capture_output=True)
        self.assertEqual(p.returncode,0,p.stderr)

    def test_numeric_aggregate_having_and_comment_explain(self):
        self.assert_reference("SELECT b, AVG(a) AS av, SUM(a) AS total FROM R GROUP BY b HAVING AVG(a) > 1 AND SUM(a) > 2")
        p=self.sql("-- leading comment\n EXPLAIN ANALYZE SELECT name FROM R WHERE a > 1")
        self.assertEqual(json.loads(p.stdout)["row_count"],3)

    def test_spilled_hash_group_and_distinct(self):
        csv=self.path/"hash.csv";csv.write_text("".join(f"{i},{i},{'z'*190}\n" for i in range(1200)))
        call("storage","load","--db",self.db,"--table","R","--file",csv)
        child={"op":"seqscan","table":"R"}
        distinct={"op":"distinct","mode":"hash","child":{"op":"project","columns":["R.a"],"child":child}}
        self.assertEqual(self.runplan(distinct,count=True)["row_count"],1200)
        group={"op":"group_by","mode":"hash","keys":["R.a"],"aggregates":[["count","*"]],"child":child}
        self.assertEqual(self.runplan(group,count=True)["row_count"],1200)

    def test_policy_example_and_determinism(self):
        f = self.path / "trace.txt"
        f.write_text("1\n2\n3\n1\n4\n2\n")
        for policy, expected in [("lru", (1, 5, 2)), ("clock", (2, 4, 1))]:
            r = []
            for _ in range(2):
                r.append(json.loads(call("storage", "trace", "--db", self.db, "--file", f,
                                         "--frames", 3, "--policy", policy, "--json").stdout))
            self.assertEqual(r[0], r[1])
            self.assertEqual(tuple(r[0][k] for k in ["hits", "misses", "evictions"]), expected)
            self.assertEqual(r[0]["reads"], expected[1])
            self.assertEqual(r[0]["writes"], 0)

    def test_csv_utf8_and_restart(self):
        call("storage", "create-table", "--db", self.db, "--name", "C", "--schema", "a:INT,b:VARCHAR(5)")
        csv = self.path / "c.csv"
        csv.write_text('42,"a,b"\n-7,"x""y"\n8,éé\n', encoding="utf-8")
        call("storage", "load", "--db", self.db, "--table", "C", "--file", csv)
        got=json.loads(call("storage", "scan", "--db", self.db, "--table", "C", "--json").stdout)
        self.assertEqual(got["rows"], [[42,"a,b"],[-7,'x"y'],[8,"éé"]])
        csv.write_text("9,ééé\n")
        p=call("storage","load","--db",self.db,"--table","C","--file",csv,ok=False)
        self.assertNotEqual(p.returncode,0)
        self.assertIn("line 1",p.stderr)
        self.assertIn("column b",p.stderr)

    def test_projection_bags_and_distinct(self):
        self.assert_reference("SELECT b FROM R")
        self.assert_reference("SELECT DISTINCT b FROM R")
        self.assertNotIn("distinct", json.dumps(self.compile("SELECT b FROM R")))

    def test_alias_self_join_and_subquery(self):
        for q in ["SELECT e.name, m.name AS manager FROM R e JOIN R m ON e.b = m.b",
                  "SELECT t.b, S.c FROM (SELECT b, COUNT(*) AS n FROM R GROUP BY b) AS t JOIN S ON t.b = S.b WHERE t.n > 1"]:
            self.assert_reference(q)
        self.assertEqual(json.dumps(self.compile("SELECT e.a, m.a FROM R e JOIN R m ON e.a = m.a")).count('"rename"'),2)

    def test_star_three_tables(self):
        self.assert_reference("SELECT * FROM R, S, E")
        p=self.compile("SELECT * FROM R, S, E")
        self.assertEqual(p["columns"],["R.a","R.b","R.name","S.b","S.c","E.a","E.b"])

    def test_name_errors(self):
        cases=[("SELECT b FROM R, S", "ambiguity", "R.b"),
               ("SELECT a FROM Missing", "name", "table"),
               ("SELECT missing FROM R", "name", "column"),
               ("SELECT * FROM R, R", "name", "duplicate alias"),
               ("SELECT x.a FROM R", "name", "alias")]
        for q,category,term in cases:
            p=self.compile(q,ok=False)
            self.assertNotEqual(p.returncode,0)
            for text in [category,term,"line","column"]:self.assertIn(text,p.stderr)
            self.assertNotIn("Exception",p.stderr)

    def test_union_all_and_set_semantics(self):
        for op in ["UNION ALL","UNION","INTERSECT","EXCEPT"]:
            self.assert_reference(f"SELECT b FROM R {op} SELECT b FROM S")
        self.assertEqual(self.compile("SELECT b FROM R UNION ALL SELECT b FROM S")["op"],"union_all")
        self.assertEqual(self.compile("SELECT b FROM R UNION SELECT b FROM S")["op"],"union")
        p=self.compile("SELECT a FROM R UNION SELECT name FROM R",ok=False)
        self.assertIn("schema",p.stderr)

    def test_group_where_having_placement(self):
        q="SELECT b, COUNT(*) AS n, AVG(a) AS av FROM R WHERE a > 0 GROUP BY b HAVING COUNT(*) > 1 ORDER BY n DESC LIMIT 10"
        self.assert_reference(q)
        p=self.compile(q)
        self.assertEqual([p["op"],p["child"]["op"],p["child"]["child"]["op"]],["limit","sort","project"])
        h=p["child"]["child"]["child"]
        self.assertEqual(h["condition"],"n > 1")
        self.assertEqual(h["child"]["op"],"group_by")
        self.assertEqual(h["child"]["child"]["op"],"select")

    def test_aggregate_errors(self):
        for q in ["SELECT a, COUNT(*) FROM R GROUP BY b", "SELECT a FROM R WHERE COUNT(*) > 1", "SELECT SUM(name) FROM R", "SELECT b FROM R GROUP BY b HAVING a > 1"]:
            p=self.compile(q,ok=False)
            self.assertNotEqual(p.returncode,0)
            self.assertTrue("aggregate" in p.stderr or "type" in p.stderr,p.stderr)

    def test_order_by_unselected_and_alias(self):
        for q in ["SELECT name FROM R ORDER BY a DESC, name", "SELECT a AS x FROM R ORDER BY x DESC", "SELECT name AS n FROM R WHERE a > 0 ORDER BY a, n"]:
            self.assert_reference(q)
        self.assertEqual(self.compile("SELECT name FROM R ORDER BY a")["op"],"sort")

    def test_type_error_and_lexing(self):
        p=self.compile("SELECT a FROM R WHERE a > '30'",ok=False)
        self.assertIn("type",p.stderr)
        self.assert_reference("-- comment\n SeLeCt name FROM R WHERE NOT (a <> +1 AND name = 'b;ob') OR a >= -3")
        p=call("sql","parse","--query","SELECT * FROM R WHERE name = 'x",ok=False)
        self.assertIn("lexical",p.stderr)

    def test_global_empty_aggregates(self):
        self.assertEqual(self.rows("SELECT COUNT(*) FROM E"),[[0]])
        self.assertEqual(self.rows("SELECT a, COUNT(*) FROM E GROUP BY a"),[])
        self.assertNotEqual(self.sql("SELECT AVG(a) FROM E",ok=False).returncode,0)
        self.assert_reference("SELECT COUNT(*) FROM R")

    def test_all_fifteen_frontend_cases_four_table_forms(self):
        comma="SELECT r.a FROM R r, S s, E e, R t WHERE r.b = s.b AND s.b = e.b AND e.a = t.a"
        explicit="SELECT r.a FROM R r JOIN S s ON r.b = s.b JOIN E e ON s.b = e.b JOIN R t ON e.a = t.a"
        self.assert_reference(comma)
        self.assert_reference(explicit)
        self.assertIn('"cross"',json.dumps(self.compile(comma)))
        self.assertIn('"join"',json.dumps(self.compile(explicit)))

    def test_all_join_algorithms_duplicate_pairs(self):
        left={"op":"project","columns":["R.b"],"child":{"op":"filter","condition":"R.a < 3","child":{"op":"seqscan","table":"R"}}}
        right={"op":"seqscan","table":"S"}
        outputs=[]
        for algo in ["nested_loop_join","sort_merge_join","hash_join"]:
            p={"op":algo,"condition":"R.b = S.b","left":left,"right":right}
            got=self.runplan(p)
            self.assertEqual(got["row_count"],6)
            if algo=="nested_loop_join":
                self.assertEqual(got["totals"]["comparisons"],13) # filter 4 + join 3*3
            outputs.append(bag(got["rows"]))
        self.assertEqual(outputs[0],outputs[1]);self.assertEqual(outputs[1],outputs[2])

    def test_inequality_join(self):
        self.assert_reference("SELECT R.a, S.c FROM R JOIN S ON R.a < S.b")
        p={"op":"hash_join","condition":"R.a < S.b","left":{"op":"seqscan","table":"R"},"right":{"op":"seqscan","table":"S"}}
        bad=self.runplan(p,ok=False)
        self.assertIn("node hash_join",bad.stderr)

    def test_limit_stops_pulling(self):
        p={"op":"limit","n":1,"child":{"op":"filter","condition":"R.a > 0","child":{"op":"seqscan","table":"R"}}}
        got=self.runplan(p)
        self.assertEqual(got["row_count"],1)
        self.assertEqual(got["totals"]["comparisons"],1)
        p["n"]=0
        self.assertEqual(self.runplan(p)["totals"]["page_reads"],0)

    def test_hash_and_sort_distinct_group(self):
        for mode in ["sort","hash"]:
            p={"op":"distinct","mode":mode,"child":{"op":"project","columns":["R.b"],"child":{"op":"seqscan","table":"R"}}}
            self.assertEqual(bag(self.runplan(p)["rows"]),bag([[2],[3]]))
            p={"op":"group_by","mode":mode,"keys":["R.b"],"aggregates":[["count","*"],["sum","R.a"],["min","R.name"],["max","R.name"]],"child":{"op":"seqscan","table":"R"}}
            self.assertEqual(bag(self.runplan(p)["rows"]),bag([[2,3,5,"amy","bob"],[3,1,3,"zoe","zoe"]]))

    def test_early_close_blockers_and_trace_isolation(self):
        scan={"op":"seqscan","table":"R"}
        blockers=[{"op":"sort","keys":[["R.a","asc"]],"child":scan},
                  {"op":"distinct","mode":"hash","child":scan},
                  {"op":"group_by","mode":"hash","keys":["R.a"],"aggregates":[["count","*"]],"child":scan}]
        for algorithm in ["nested_loop_join","hash_join","sort_merge_join"]:
            blockers.append({"op":algorithm,"condition":"R.b = S.b","left":scan,"right":{"op":"seqscan","table":"S"}})
        for p in blockers:
            self.assertEqual(self.runplan({"op":"limit","n":1,"child":p})["row_count"],1)
        self.sql("CREATE TABLE trace (a INT); INSERT INTO trace VALUES (99)")
        path=self.path/"trace.txt";path.write_text("0\n1\n")
        call("storage","trace","--db",self.db,"--file",path,"--frames",2,"--json")
        self.assertEqual(self.rows("SELECT a FROM trace"),[[99]])
        self.assertEqual(list(self.db.glob("tmp-*.db")),[])

    def test_different_varchar_lengths_in_set_operations(self):
        self.sql("CREATE TABLE V (x VARCHAR(3)); CREATE TABLE W (y VARCHAR(20)); INSERT INTO V VALUES ('abc'); INSERT INTO W VALUES ('longer than three');")
        self.assertEqual(bag(self.rows("SELECT x FROM V UNION SELECT y FROM W")),bag([["abc"],["longer than three"]]))
        self.assertEqual(self.rows("SELECT DISTINCT t.x FROM (SELECT x FROM V UNION ALL SELECT y FROM W) AS t ORDER BY t.x"),[["abc"],["longer than three"]])

    def test_unknown_physical_columns_and_schema(self):
        for p,term in [({"op":"project","columns":["bad"],"child":{"op":"seqscan","table":"R"}},"unknown column"),
                       ({"op":"wat"},"unknown physical"),
                       ({"op":"filter","condition":"R.a = 'x'","child":{"op":"seqscan","table":"R"}},"type"),
                       ({"op":"nested_loop_join","condition":"1 = 1","left":{"op":"seqscan","table":"R"},"right":{"op":"seqscan","table":"R"}},"duplicate qualified")]:
            self.assertIn(term,self.runplan(p,ok=False).stderr)

    def test_statistics_idempotent_exact(self):
        args=("opt","analyze","--db",self.db,"--table","R","--frames",4,"--buckets",2)
        a=json.loads(call(*args).stdout);b=json.loads(call(*args).stdout)
        self.assertEqual(a,b)
        self.assertEqual(a["n_tuples"],4)
        self.assertEqual(a["columns"]["a"]["ndv"],3)
        self.assertEqual(a["columns"]["name"]["min"],"amy")
        self.assertEqual(sum(h["count"] for h in a["columns"]["a"]["hist"]),4)

    def test_rewrites_preserve_bags(self):
        queries=["SELECT R.name FROM R, S WHERE R.b = S.b AND R.a > 1 AND S.c > 8",
                 "SELECT x.name FROM R x WHERE x.a > 1",
                 "SELECT b FROM R GROUP BY b HAVING b > 2",
                 "SELECT t.b FROM (SELECT b FROM R UNION ALL SELECT b FROM S) AS t WHERE t.b > 2"]
        for q in queries:
            expected=bag(self.oracle.execute(q).fetchall())
            for rule in range(1,8):
                self.assertEqual(bag(self.rows(q,extra=("--disable-rule",str(rule)))),expected,(q,rule))

    def test_opt_plan_direct_execution_and_determinism(self):
        logical=self.compile("SELECT R.name, S.c FROM R, S WHERE R.b = S.b AND R.a > 1")
        path=self.path/"logical.json";path.write_text(json.dumps(logical))
        args=("opt","plan","--db",self.db,"--logical",path,"--frames",4,"--json")
        a=json.loads(call(*args).stdout);b=json.loads(call(*args).stdout)
        self.assertEqual(a,b)
        first=self.runplan(a);second=self.runplan(a)
        self.assertEqual(first["totals"],second["totals"])
        self.assertEqual(bag(first["rows"]),bag(self.oracle.execute("SELECT R.name, S.c FROM R, S WHERE R.b = S.b AND R.a > 1")))

    def test_random_reference_queries(self):
        rng=random.Random(3005)
        for _ in range(12):
            n=rng.randrange(0,5)
            q=f"SELECT R.b, COUNT(*) AS n, SUM(R.a) AS total FROM R JOIN S ON R.b = S.b WHERE R.a > {n} GROUP BY R.b ORDER BY n DESC"
            self.assert_reference(q)

    def test_sort_eighty_pages_at_four_frames_and_skew(self):
        csv=self.path/"large.csv"
        csv.write_text("".join(f"{i%7},{0 if i%5<2 else i%53},{'x'*190}\n" for i in range(1800,-1,-1)))
        call("storage","load","--db",self.db,"--table","R","--file",csv)
        p={"op":"sort","keys":[["R.b","asc"],["R.a","desc"]],"child":{"op":"seqscan","table":"R"}}
        out=self.runplan(p)
        self.assertEqual(out["row_count"],1805)
        self.assertEqual(out["rows"],sorted(out["rows"],key=lambda x:(x[1],-x[0])))
        # Oversized duplicate run on the inner side must spill, not pair once.
        for algo in ["hash_join","sort_merge_join"]:
            p={"op":algo,"condition":"R.b = S.b","left":{"op":"seqscan","table":"R"},"right":{"op":"seqscan","table":"S"}}
            out=self.runplan(p,count=True)
            expected=2*(3+sum(1 for i in range(1801) if (0 if i%5<2 else i%53)==2))+sum(1 for i in range(1801) if (0 if i%5<2 else i%53)==4)
            self.assertEqual(out["row_count"],expected)


if __name__=="__main__":
    unittest.main()
