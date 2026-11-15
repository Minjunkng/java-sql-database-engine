#!/usr/bin/env python3
"""Regression checks for the corrected Project 2 integration boundaries.

Run: python3 -m unittest discover -s tests -p test_review_fixes.py -v
Each run uses disposable database files and does not edit application sources.
Requires Java 17+ with the compiler module,
Python 3, and make. SQLite is used only as a local test oracle.
"""
import collections
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest


PROJECT = Path(__file__).resolve().parents[1]
HERE = Path(__file__).resolve().parent


def bag(rows):
    return collections.Counter(tuple(row) for row in rows)


class ReviewRegressions(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        build = subprocess.run(["make", "-s", "all"], cwd=PROJECT,
                               text=True, capture_output=True, timeout=120)
        if build.returncode:
            raise RuntimeError(build.stdout + build.stderr)
        cls.temp = tempfile.TemporaryDirectory(prefix="review-run-", dir=HERE)
        cls.work = Path(cls.temp.name)
        cls.db = cls.work / "fixtures"
        cls.java = ["sh", str(PROJECT / "tools/java.sh")]
        cls.command = cls.java + ["-cp", str(PROJECT / "build"), "db.Main"]
        cls.oracle = sqlite3.connect(":memory:")
        setup = """
        CREATE TABLE R (a INT, b INT, v VARCHAR(10));
        CREATE TABLE S (a INT, b INT);
        CREATE TABLE T (a INT);
        INSERT INTO R VALUES (0, 7, 'x');
        INSERT INTO R VALUES (1, 3, 'a');
        INSERT INTO R VALUES (2, 5, 'b');
        INSERT INTO S VALUES (1, 4);
        INSERT INTO S VALUES (2, 6);
        INSERT INTO T VALUES (1);
        INSERT INTO T VALUES (2);
        """
        cls.oracle.executescript(setup)
        cls.run_db("database", "--db", cls.db, "--frames", 4, "--query", setup)
        cls.bridge_build = cls.work / "bridge-build"
        cls.bridge_build.mkdir()
        result = subprocess.run(cls.java + ["-m", "jdk.compiler/com.sun.tools.javac.Main",
                                "-cp", str(PROJECT / "build"), "-d", str(cls.bridge_build),
                                str(HERE / "java" / "ReviewBridge.java")], cwd=PROJECT,
                                text=True, capture_output=True, timeout=60)
        if result.returncode:
            raise RuntimeError(result.stdout + result.stderr)

    @classmethod
    def tearDownClass(cls):
        cls.oracle.close()
        cls.temp.cleanup()

    @classmethod
    def invoke(cls, *args):
        return subprocess.run(cls.command + list(map(str, args)), cwd=PROJECT,
                              text=True, capture_output=True, timeout=30)

    @classmethod
    def run_db(cls, *args):
        result = cls.invoke(*args)
        if result.returncode:
            raise AssertionError(f"Command failed: {' '.join(map(str, args))}\n{result.stderr}")
        return result

    def sql(self, query, *extra):
        return json.loads(self.run_db("database", "--db", self.db, "--frames", 4,
                                     "--query", query, *extra).stdout)

    def assert_reference(self, query):
        expected = self.oracle.execute(query).fetchall()
        # Establish that the executor and fixture agree before testing optimization.
        self.assertEqual(bag(self.sql(query, "--no-opt")["rows"]), bag(expected))
        self.assertEqual(bag(self.sql(query)["rows"]), bag(expected))

    def run_physical(self, plan, db=None, frames=4, count_only=False):
        path = self.work / "physical.json"
        path.write_text(json.dumps(plan))
        args = ["exec", "run", "--db", db or self.db, "--frames", frames,
                "--plan", path, "--json"]
        if count_only:
            args.append("--count-only")
        return json.loads(self.run_db(*args).stdout)

    def bridge(self, mode, *extra):
        import os
        cp = os.pathsep.join([str(PROJECT / "build"), str(self.bridge_build)])
        result = subprocess.run(self.java + ["-cp", cp, "ReviewBridge", mode,
                                str(self.db), *extra], cwd=PROJECT,
                                text=True, capture_output=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)

    def test_01_constant_false_on_is_preserved(self):
        self.assert_reference("SELECT R.a, S.a FROM R JOIN S ON 1 = 0")

    def test_02_single_input_on_is_preserved(self):
        for condition in ["R.a > 0", "S.a > 1", "R.a = R.b"]:
            with self.subTest(condition=condition):
                self.assert_reference(f"SELECT R.a, S.a FROM R JOIN S ON {condition}")

    def test_03_three_relation_or_can_be_planned(self):
        self.assert_reference("SELECT R.a, S.a, T.a FROM R JOIN S ON 1 = 1 JOIN T "
                              "ON R.a = T.a OR S.a = T.a")

    def test_04_filter_above_global_count_stays_above_it(self):
        group = {"op": "group_by", "keys": [], "aggregates": [["count", "*", "n"]],
                 "child": {"op": "scan", "table": "R"}}
        logical = {"op": "select", "condition": "1 = 0", "child": group}
        path = self.work / "logical.json"
        path.write_text(json.dumps(logical))
        args = ["opt", "plan", "--db", self.db, "--frames", 4, "--logical", path]
        baseline = json.loads(self.run_db(*args, "--no-opt").stdout)
        optimized = json.loads(self.run_db(*args).stdout)
        self.assertEqual(self.run_physical(baseline)["rows"], [])
        self.assertEqual(self.run_physical(optimized)["rows"], [])

    def test_05_sort_supports_valid_wide_rows_at_four_frames(self):
        db = self.work / "wide-db"
        schema = ",".join(f"c{i}:INT" for i in range(512))
        self.run_db("storage", "create-table", "--db", db, "--name", "W", "--schema", schema)
        csv_path = self.work / "wide.csv"
        csv_path.write_text("\n".join(",".join([str(n)] * 512) for n in [2, 1]) + "\n")
        self.run_db("storage", "load", "--db", db, "--table", "W", "--file", csv_path)
        plan = {"op": "sort", "keys": [["W.c0", "asc"]],
                "child": {"op": "seqscan", "table": "W"}}
        self.assertEqual(self.run_physical(plan, db=db, frames=5, count_only=True)["row_count"], 2)
        self.assertEqual(self.run_physical(plan, db=db, frames=4, count_only=True)["row_count"], 2)

    def test_packed_sort_merges_maximum_width_records_and_releases_pages(self):
        db = self.work / "maximum-width-db"
        schema = ",".join(f"c{i}:INT" for i in range(1021))
        self.run_db("storage", "create-table", "--db", db, "--name", "W", "--schema", schema)
        csv_path = self.work / "maximum-width.csv"
        csv_path.write_text("\n".join(",".join([str(n)] * 1021) for n in range(6, 0, -1)) + "\n")
        self.run_db("storage", "load", "--db", db, "--table", "W", "--file", csv_path)
        sort = {"op": "sort", "keys": [["W.c1020", "asc"]],
                "child": {"op": "seqscan", "table": "W"}}
        plan = {"op": "project", "columns": ["W.c0"], "child": sort}
        result = self.run_physical(plan, db=db, frames=4)
        self.assertEqual(result["rows"], [[n] for n in range(1, 7)])
        self.assertGreater(next(n for n in result["operators"] if n["op"] == "sort")
                           ["details"]["initial_runs"], 1)
        self.assertLessEqual(result["memory"]["peak_frames"], 4)
        self.assertEqual(result["memory"]["pinned_at_close"], 0)
        early = self.run_physical({"op": "limit", "n": 1, "child": plan}, db=db, frames=4)
        self.assertEqual(early["rows"], [[1]])
        self.assertEqual(early["memory"]["pinned_at_close"], 0)
        self.assertEqual(list(db.glob("tmp-*.db")), [])

    def test_06_table_name_cannot_alias_catalog_backing_file(self):
        db = self.work / "catalog-db"
        created = self.invoke("database", "--db", db, "--frames", 4,
                              "--query", "CREATE TABLE catalog(a INT)")
        if created.returncode:
            # A clear reserved-name rejection also prevents this collision.
            self.assertIn("catalog", created.stderr.lower())
            return
        self.run_db("database", "--db", db, "--frames", 4,
                    "--query", "INSERT INTO catalog VALUES(7)")
        rows = json.loads(self.run_db("database", "--db", db, "--frames", 4,
                                     "--query", "SELECT * FROM catalog").stdout)["rows"]
        self.assertEqual(rows, [[7]])

    def test_07_bad_mode_names_node_and_field(self):
        for op in ["distinct", "group_by"]:
            for value in [None, 7, False, [], {}, "unsupported"]:
                with self.subTest(op=op, mode=value):
                    plan = {"op": op, "mode": value,
                            "child": {"op": "seqscan", "table": "R"}}
                    if op == "group_by":
                        plan.update(keys=["R.a"], aggregates=[["count", "*"]])
                    path = self.work / "invalid.json"
                    path.write_text(json.dumps(plan))
                    result = self.invoke("exec", "run", "--db", self.db, "--frames", 4,
                                         "--plan", path, "--count-only")
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(op, result.stderr)
                    self.assertIn("mode", result.stderr)

    def test_reserved_name_rejected_by_sql_check_and_compile(self):
        for command in ["check", "compile"]:
            with self.subTest(command=command):
                result = self.invoke("sql", command, "--db", self.db, "--query",
                                     "CREATE TABLE catalog(a INT)")
                self.assertNotEqual(result.returncode, 0)
                for term in ["schema", "catalog", "line", "column"]:
                    self.assertIn(term, result.stderr)
        self.assertEqual(self.sql("SELECT a FROM R")["rows"], [[0], [1], [2]])

    def test_join_predicates_survive_disabled_rewrites(self):
        queries = ["SELECT R.a,S.a FROM R JOIN S ON 1 = 0",
                   "SELECT R.a,S.a FROM R JOIN S ON R.a > 0",
                   "SELECT R.a,S.a FROM R JOIN S ON R.a = S.a AND R.b > S.b",
                   "SELECT R.a,S.a,T.a FROM R JOIN S ON 1 = 1 JOIN T "
                   "ON R.a = T.a OR S.a = T.a"]
        for query in queries:
            expected = bag(self.oracle.execute(query).fetchall())
            for rule in range(1, 8):
                with self.subTest(query=query, disabled_rule=rule):
                    actual = self.sql(query, "--disable-rule", str(rule))["rows"]
                    self.assertEqual(bag(actual), expected)

    def test_compound_query_keeps_module_three_block_clause_scope(self):
        # M3 sections 2 and 5 apply set operators after each complete block.
        query = "SELECT a FROM R UNION ALL SELECT a FROM S ORDER BY a DESC LIMIT 1"
        self.assertEqual(self.sql(query)["rows"], [[0], [1], [2], [2]])

    def test_08_algebra_adapter_resolves_unqualified_projection(self):
        self.assertEqual(bag(self.bridge("adapter", "project[R.a](R)")["rows"]),
                         bag([[0], [1], [2]]))
        actual = self.bridge("adapter", "project[a](R)")
        self.assertNotIn("error", actual, actual)
        self.assertEqual(bag(actual["rows"]), bag([[0], [1], [2]]))

    def test_09_bag_api_intersection_agrees_with_its_set_logical_plan(self):
        actual = self.bridge("intersect")
        self.assertEqual(actual["logical"]["op"], "intersect")
        self.assertEqual(actual["rows"], [[1]])

    def test_10_bag_api_difference_agrees_with_its_set_logical_plan(self):
        actual = self.bridge("minus")
        self.assertEqual(actual["logical"]["op"], "except")
        self.assertEqual(actual["rows"], [[1]])

    def test_11_join_cost_includes_producing_filtered_inputs(self):
        db = self.work / "cost-db"
        self.run_db("database", "--db", db, "--frames", 4, "--query",
                    "CREATE TABLE L(a INT,v VARCHAR(255)); CREATE TABLE S(a INT); "
                    "INSERT INTO S VALUES(199)")
        csv_path = self.work / "cost.csv"
        csv_path.write_text("".join(f"{i},{'x' * 250}\n" for i in range(200)))
        self.run_db("storage", "load", "--db", db, "--table", "L", "--file", csv_path)
        self.run_db("opt", "analyze", "--db", db, "--table", "L", "--frames", 4,
                    "--buckets", 4)
        query = "SELECT L.a,S.a FROM L JOIN S ON L.a = S.a WHERE L.a = 199"
        logical = json.loads(self.run_db("sql", "compile", "--db", db,
                                         "--query", query).stdout)
        path = self.work / "cost-logical.json"
        path.write_text(json.dumps(logical))
        physical = json.loads(self.run_db("opt", "plan", "--db", db, "--frames", 4,
                                          "--logical", path).stdout)
        node = physical
        while not node["op"].endswith("join"):
            node = node["child"]
        required_child_cost = max(node["left"]["est_cost"], node["right"]["est_cost"])
        # This join has no early exit and must drain both children. The model
        # must at least include the 14-page scan it itself assigns to L.
        self.assertGreaterEqual(node["est_cost"], required_child_cost,
                                json.dumps(node, indent=2))

    def test_empty_aggregate_failure_precedes_json_output(self):
        self.run_db("database", "--db", self.db, "--query", "CREATE TABLE EmptyExecution(a INT)")
        for function in ["SUM", "AVG", "MIN", "MAX"]:
            with self.subTest(function=function):
                result = self.invoke("database", "--db", self.db, "--frames", 4,
                                     "--query", f"SELECT {function}(a) FROM EmptyExecution")
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")
                self.assertIn("undefined", result.stderr)
                self.assertEqual(len(result.stderr.splitlines()), 1)
        self.assertEqual(self.sql("SELECT COUNT(*) FROM EmptyExecution")["rows"], [[0]])
        plan = {"op": "group_by", "keys": [], "aggregates": [["sum", "EmptyExecution.a"]],
                "child": {"op": "seqscan", "table": "EmptyExecution"}}
        path = self.work / "empty-aggregate.json"
        path.write_text(json.dumps(plan))
        result = self.invoke("exec", "run", "--db", self.db, "--frames", 4,
                             "--plan", path, "--json")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")

    def alias_file(self, existing, alias):
        if alias.exists() and os.path.samefile(existing, alias):
            return
        try:
            os.link(existing, alias)
        except OSError as ex:
            self.skipTest(f"Filesystem alias probe unavailable: {ex}")

    def test_table_file_alias_is_refused_without_mutating_original(self):
        db = self.work / "file-alias-db"
        self.run_db("database", "--db", db, "--query",
                    "CREATE TABLE Case(a INT); INSERT INTO Case VALUES(7)")
        self.alias_file(db / "Case.db", db / "case.db")
        for module, command in [("database", None), ("sql", "check"), ("sql", "compile")]:
            with self.subTest(module=module, command=command):
                args = [module] + ([command] if command else [])
                result = self.invoke(*args, "--db", db, "--query", "CREATE TABLE case(a INT)")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("alias", result.stderr)
        rows = json.loads(self.run_db("database", "--db", db, "--query",
                                     "SELECT a FROM Case").stdout)["rows"]
        self.assertEqual(rows, [[7]])
        result = self.invoke("sql", "check", "--db", db, "--query", "SELECT a FROM case")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("unknown table", result.stderr)

    def test_metadata_file_alias_is_refused(self):
        db = self.work / "metadata-alias-db"
        self.run_db("database", "--db", db, "--query",
                    "CREATE TABLE Safe(a INT); INSERT INTO Safe VALUES(9)")
        self.alias_file(db / "catalog.db", db / "Catalog.db")
        result = self.invoke("database", "--db", db, "--query", "CREATE TABLE Catalog(a INT)")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("alias", result.stderr)
        self.assertEqual(json.loads(self.run_db("database", "--db", db, "--query",
                                              "SELECT a FROM Safe").stdout)["rows"], [[9]])

    def test_case_distinct_names_remain_distinct_on_supporting_filesystems(self):
        db = self.work / "distinct-case-db"
        self.run_db("database", "--db", db, "--query",
                    "CREATE TABLE Case(a INT); INSERT INTO Case VALUES(7)")
        if (db / "case.db").exists():
            self.skipTest("Filesystem does not support these case-distinct filenames")
        self.run_db("database", "--db", db, "--query",
                    "CREATE TABLE case(a INT); INSERT INTO case VALUES(8)")
        for name, expected in [("Case", [[7]]), ("case", [[8]])]:
            actual = json.loads(self.run_db("database", "--db", db, "--query",
                                           f"SELECT a FROM {name}").stdout)["rows"]
            self.assertEqual(actual, expected)

    def optimized_plan(self, query):
        path = self.work / "projection-demand.json"
        path.write_text(self.run_db("sql", "compile", "--db", self.db, "--query", query).stdout)
        return json.loads(self.run_db("opt", "plan", "--db", self.db, "--frames", 4,
                                      "--logical", path).stdout)

    def test_projection_demand_crosses_join_order_restoration(self):
        query = "SELECT r.v FROM R r JOIN S s ON r.a = s.a WHERE r.b > 0 AND s.b > 0"
        plan = self.optimized_plan(query)
        self.assertEqual(bag(self.run_physical(plan)["rows"]),
                         bag(self.oracle.execute(query).fetchall()))
        def join(node):
            if node["op"].endswith("_join"):
                return node
            for key in ["child", "left", "right"]:
                if key in node:
                    found = join(node[key])
                    if found is not None:
                        return found
            return None
        joined = join(plan)
        self.assertIsNotNone(joined)
        for column in ["r.b", "s.b"]:
            probe = {"op": "project", "columns": [column], "child": joined}
            path = self.work / "unused-join-column.json"
            path.write_text(json.dumps(probe))
            result = self.invoke("exec", "run", "--db", self.db, "--frames", 4, "--plan", path)
            self.assertNotEqual(result.returncode, 0, f"Unused column survived pruning: {column}")
            self.assertIn("unknown column", result.stderr)

    def test_projection_demand_preserves_union_positions_and_aliases(self):
        for column in ["x", "y"]:
            with self.subTest(column=column):
                query = (f"SELECT t.{column} FROM (SELECT b AS x,a AS y FROM R "
                         "UNION ALL SELECT b AS q,a AS z FROM S) AS t")
                self.assert_reference(query)
        self.assert_reference("SELECT t.first FROM (SELECT a AS first,a AS second FROM R) AS t")

    def test_projection_demand_preserves_full_tuple_set_identity(self):
        setup = """CREATE TABLE IdentityLeft(a INT,b INT); CREATE TABLE IdentityRight(a INT,b INT);
        INSERT INTO IdentityLeft VALUES(1,10); INSERT INTO IdentityLeft VALUES(1,20);
        INSERT INTO IdentityRight VALUES(1,30);"""
        self.run_db("database", "--db", self.db, "--query", setup)
        self.oracle.executescript(setup)
        for operation in ["UNION", "INTERSECT", "EXCEPT"]:
            with self.subTest(operation=operation):
                query = (f"SELECT t.x FROM (SELECT a AS x,b AS y FROM IdentityLeft {operation} "
                         "SELECT a,b FROM IdentityRight) AS t")
                self.assert_reference(query)


if __name__ == "__main__":
    unittest.main(verbosity=2)
