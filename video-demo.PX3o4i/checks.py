import collections
import csv
import json
import subprocess
import sys
from pathlib import Path
root = Path.cwd()
d = Path(sys.argv[1])
mode = sys.argv[2]
db = d / 'db'

def run(*args):
    return subprocess.run(['sh', *map(str, args)], cwd=root, text=True, capture_output=True)

def execute(*args):
    p = run(*args)
    if p.returncode: raise RuntimeError(p.stderr)
    return json.loads(p.stdout)

def bag(rows):
    return collections.Counter(tuple(round(v,4) if isinstance(v,float) else v for v in r) for r in rows)

def resources(r):
    m = r['memory']
    assert m['peak_frames'] <= 4, m
    assert m['pinned_at_close'] == 0 and m['working_bytes_at_close'] == 0, m
    assert not list(db.glob('tmp-*.db')), 'temporary files remain'

def physical(name, count=False):
    args = ['exec', 'run', '--db', db, '--plan', d/(name+'.json'), '--frames', 4, '--json']
    if count: args.append('--count-only')
    r = execute(*args)
    resources(r)
    return r

def query(text, *options):
    result = execute('database', '--db', db, '--frames', 4, '--query', text, *options)
    resources(result)
    return result

def nodes(plan):
    yield plan
    for key in ('child', 'left', 'right'):
        if key in plan:
            yield from nodes(plan[key])

if mode == 'traces':
    provenance = json.loads((root / 'measurements/trace_provenance.json').read_text())
    expected = {
        (Path(trace['path']).name, trace['sha256'], str(frames), policy, 'synthetic')
        for trace in provenance['synthetic_traces']
        for frames in (4, 16, 64, 256)
        for policy in ('lru', 'clock')
    }
    with (d / 'trace-runs.csv').open(newline='') as source:
        rows = list(csv.DictReader(source))
    actual = {
        (r['trace'], r['sha256'], r['frames'], r['policy'], r['declared_source'])
        for r in rows
    }
    assert len(rows) == len(expected) == 40 and actual == expected
    print('PASS 40 policy/frame runs with synthetic labels and matching input hashes.')
elif mode == 'sql':
    cases = [
      ('bag projection', 'SELECT b FROM R', [[2],[2],[2],[3]], False),
      ('explicit DISTINCT', 'SELECT DISTINCT b FROM R', [[2],[3]], False),
      ('UNION ALL', 'SELECT b FROM R UNION ALL SELECT b FROM S', [[2]]*5+[[3],[4]], False),
      ('UNION', 'SELECT b FROM R UNION SELECT b FROM S', [[2],[3],[4]], False),
      ('INTERSECT', 'SELECT b FROM R INTERSECT SELECT b FROM S', [[2]], False),
      ('EXCEPT', 'SELECT b FROM R EXCEPT SELECT b FROM S', [[3]], False),
      ('hidden ORDER BY and alias', 'SELECT name AS label FROM R ORDER BY a DESC, name', [['zoe'],['amy'],['amy'],['bob']], True),
      ('all five aggregates and HAVING', 'SELECT b, COUNT(*) AS n, SUM(a) AS total, AVG(a) AS mean, MIN(name) AS first_name, MAX(name) AS last_name FROM R WHERE a > 0 GROUP BY b HAVING COUNT(*) > 1 ORDER BY n DESC LIMIT 1', [[2,3,5,1.6667,'amy','bob']], True),
      ('COUNT on empty input', 'SELECT COUNT(*) FROM E', [[0]], False),
      ('grouped empty input', 'SELECT a, COUNT(*) FROM E GROUP BY a', [], False),
      ('self join with aliases', 'SELECT e.a, m.a AS manager FROM R e JOIN R m ON e.a = m.a', [[1,1]]+[[2,2]]*4+[[3,3]], False),
      ('FROM subquery', 'SELECT t.b, S.c FROM (SELECT b, COUNT(*) AS n FROM R GROUP BY b) AS t JOIN S ON t.b = S.b WHERE t.n > 1', [[2,8],[2,9]], False),
      ('three-table star on empty product', 'SELECT * FROM R, S, E', [], False),
      ('NOT/AND/OR precedence', 'SELECT a FROM R WHERE NOT (a = 1 AND b = 2) OR a > 2', [[2],[2],[3]], False),
      ('inequality join', 'SELECT R.a, S.c FROM R JOIN S ON R.a < S.b', [[1,8],[1,9],[1,10],[2,10],[2,10],[3,10]], False),
      ('LIMIT', 'SELECT a FROM R LIMIT 1', [[1]], True),
      ('final SELECT block ORDER BY and LIMIT',
       'SELECT b FROM R UNION ALL SELECT b FROM S ORDER BY b DESC LIMIT 1',
       [[2], [2], [2], [3], [4]], True),
      ('UNION ALL aliases by position',
       'SELECT t.x FROM (SELECT b AS x, a AS y FROM R UNION ALL SELECT b AS q, c AS z FROM S) AS t',
       [[2]] * 5 + [[3], [4]], False),
      ('UNION preserves whole-tuple identity',
       'SELECT t.b FROM (SELECT b, a FROM R UNION SELECT b, c FROM S) AS t',
       [[2]] * 4 + [[3], [4]], False),
    ]
    for i,(name,q,want,ordered) in enumerate(cases,1):
        r = execute('database','--db',db,'--frames',4,'--query',q)
        resources(r)
        assert (r['rows']==want if ordered else bag(r['rows'])==bag(want)), (name,r['rows'])
        if name.startswith('three-table'): assert len(r['schema'])==7
        print(f'PASS {i:02}: {name} — {r["row_count"]} rows')
    print(f'{len(cases)} live SQL checks passed.')
elif mode == 'errors':
    cases = [
      ('ambiguity','SELECT b FROM R, S'),
      ('type',"SELECT a FROM R WHERE a > '30'"),
      ('aggregate','SELECT a, COUNT(*) FROM R GROUP BY b'),
      ('aggregate','SELECT a FROM R WHERE COUNT(*) > 1'),
      ('name','SELECT * FROM Missing'),
      ('name','SELECT missing FROM R'),
      ('name','SELECT * FROM R, R'),
      ('schema','SELECT a FROM R UNION SELECT name FROM R'),
      ('lexical',"SELECT * FROM R WHERE name = 'bob"),
      ('syntax','SELECT a FROM R WHERE (a = 1'),
      ('schema', 'CREATE TABLE catalog(a INT)'),
    ]
    for i,(category,q) in enumerate(cases,1):
        p = run('sql','check','--db',db,'--query',q)
        assert p.returncode==1 and category in p.stderr and 'line' in p.stderr and 'column' in p.stderr, (q,p.stderr)
        print(f'PASS rejection {i:02} [exit {p.returncode}]: {p.stderr.strip()}')
    catalog = db / 'catalog.db'
    before = catalog.read_bytes()
    p = run('storage', 'create-table', '--db', db, '--name', 'catalog', '--schema', 'a:INT')
    assert p.returncode == 1 and 'reserved' in p.stderr, p.stderr
    assert catalog.read_bytes() == before
    print('PASS storage rejected the reserved table name and preserved catalog.db.')
    for function in ('SUM', 'AVG', 'MIN', 'MAX'):
        p = run('database', '--db', db, '--frames', 4,
                '--query', f'SELECT {function}(a) FROM E')
        assert p.returncode == 1 and 'undefined' in p.stderr, p.stderr
        assert p.stdout == '' and len(p.stderr.splitlines()) == 1, (p.stdout, p.stderr)
        print(f'PASS empty {function} failed with one stderr line and empty stdout.')
    assert not list(db.glob('tmp-*.db'))
elif mode == 'physical':
    outputs = []
    for name in ['nested_loop_join','sort_merge_join','hash_join']:
        r = physical(name)
        assert r['row_count']==6
        if name=='nested_loop_join': assert r['totals']['comparisons']==12
        outputs.append(bag(r['rows']))
        print('PASS',name,'rows=',r['row_count'],'counters=',r['totals'])
    assert outputs[0]==outputs[1]==outputs[2]
    print('PASS all three joins return exactly the same bag, including duplicate pairs.')
    for name in ['sort','hash']:
        r = physical('distinct-'+name)
        assert bag(r['rows'])==bag([[2],[3]])
        print('PASS distinct',name)
        r = physical('group-'+name)
        assert bag(r['rows'])==bag([[2,3,5,1.6667,'amy','bob'],[3,1,3,3.0,'zoe','zoe']])
        print('PASS group_by',name,'with COUNT/SUM/AVG/MIN/MAX')
    for n in [0,1]:
        r = physical('limit-'+str(n))
        assert r['row_count']==n
        assert r['totals']['comparisons']==n
        if n==0: assert r['totals']['page_reads']==0
        print('PASS LIMIT',n,'pulls exactly',n,'filter evaluations')
    a,b = physical('hash_join'),physical('hash_join')
    assert a['totals']==b['totals'] and bag(a['rows'])==bag(b['rows'])
    print('PASS deterministic counters; elapsed wall time is deliberately excluded.')
    for op, invalid_mode in [('distinct', None), ('group_by', 7)]:
        plan = {'op': op, 'mode': invalid_mode, 'child': {'op': 'seqscan', 'table': 'R'}}
        if op == 'group_by':
            plan.update(keys=['R.b'], aggregates=[['count', '*']])
        path = d / 'bad-mode.json'
        path.write_text(json.dumps(plan), encoding='utf-8')
        p = run('exec', 'run', '--db', db, '--frames', 4, '--plan', path)
        assert p.returncode == 1 and op in p.stderr and 'mode' in p.stderr, p.stderr
        print(f'PASS {op} rejected invalid mode. {p.stderr.strip()}')
elif mode == 'sort':
    r = json.loads((d/'sorted.json').read_text())
    resources(r)
    assert len(r['rows'])==1520 and [v[0] for v in r['rows']]==list(range(1520))
    details = r['operators'][0]['details']
    assert details['initial_runs']>1
    assert (db/'Large.db').stat().st_size//4096-1==80
    print('PASS all 1,520 output keys checked in increasing order, from 0 to 1519.')
    print('80 data pages; four-frame budget; initial runs/passes:',details)
    print('memory:',r['memory'])
    print('I/O:',r['totals'])
    print('PASS no remaining temporary pages or working reservations.')
elif mode == 'wide':
    schema = (d / 'wide-schema.txt').read_text(encoding='utf-8')
    execute('storage', 'create-table', '--db', db, '--name', 'Wide', '--schema', schema)
    execute('storage', 'load', '--db', db, '--table', 'Wide', '--file', d / 'wide.csv')
    assert (db / 'Wide.db').stat().st_size == 7 * 4096
    full = physical('wide-sort')
    assert full['rows'] == [[1], [2], [3], [4], [5], [6]]
    details = next(op['details'] for op in full['operators'] if op['op'] == 'sort')
    assert details['initial_runs'] > 1
    early = physical('wide-limit')
    assert early['rows'] == [[1]]
    print('PASS six 4,084-byte rows sorted at B=4', full['rows'], details)
    print('PASS LIMIT 1 closed the merge with zero pins, reservations, or temporary files.')
elif mode == 'skew':
    for name in ['skew-hash','skew-merge']:
        r = physical(name,True)
        assert r['row_count']==4560
        details = r['operators'][0]['details']
        if name=='skew-hash': assert details['overflow_partitions']>=1
        print('PASS',name,'output rows=',r['row_count'],'details=',details,'peak_frames=',r['memory']['peak_frames'])
    print('The 80-page equal-key inner run exceeds B; three matching R rows produce 3 x 1520 rows.')
elif mode == 'optimizer':
    left_values = [1, 2, 2, 3]
    right_rows = [(2, 8), (2, 9), (4, 10)]
    cases = [
        ('constant false ON', 'SELECT R.a, S.c FROM R JOIN S ON 1 = 0', []),
        ('single-input ON', 'SELECT R.a, S.c FROM R JOIN S ON R.a > 1',
         [[a, c] for a in left_values if a > 1 for _, c in right_rows]),
        ('three-input OR',
         'SELECT r.a, s.c, t.a AS other FROM R r JOIN S s ON 1 = 1 '
         'JOIN R t ON r.a = t.a OR s.b = t.a',
         [[a, c, t] for a in left_values for b, c in right_rows
          for t in left_values if a == t or b == t]),
        ('false filter above global COUNT',
         'SELECT t.n FROM (SELECT COUNT(*) AS n FROM R) AS t WHERE 1 = 0', []),
    ]
    for label, text, expected in cases:
        optimized = query(text)
        baseline = query(text, '--no-opt')
        assert bag(optimized['rows']) == bag(baseline['rows']) == bag(expected), label
        print(f'PASS {label} gives {optimized["row_count"]} rows in both plans.')

    text = 'SELECT Large.k, S.c FROM Large JOIN S ON Large.k = S.b WHERE Large.k = 2'
    logical = execute('sql', 'compile', '--db', db, '--query', text, '--json')
    path = d / 'cost-logical.json'
    path.write_text(json.dumps(logical), encoding='utf-8')
    planned = execute('opt', 'plan', '--db', db, '--logical', path, '--frames', 4, '--json')
    joined = next(op for op in nodes(planned) if op['op'].endswith('_join'))
    filtered_input, scan = next(
        (branch, op) for branch in (joined['left'], joined['right'])
        for op in nodes(branch) if op.get('table') == 'Large'
    )
    assert filtered_input['est_pages'] == 1 and scan['est_cost'] == 80
    assert joined['est_cost'] >= scan['est_cost'] + 1
    (d / 'cost-physical.json').write_text(json.dumps(planned), encoding='utf-8')
    assert bag(physical('cost-physical')['rows']) == bag([[2, 8], [2, 9]])
    print('PASS one-page estimated output still charges the 80-page input scan.')
    print('Join estimated I/O', joined['est_cost'])
else:
    raise SystemExit('unknown check group: '+mode)
