import json, sys
r = json.load(sys.stdin)
for k in ['table', 'page_id', 'slot_count', 'free_end', 'free_space', 'slots', 'schema', 'rows', 'row_count', 'stats', 'totals', 'memory']:
    if k in r: print(k + ':', json.dumps(r[k], ensure_ascii=False))
for node in r.get('operators', []):
    if node.get('details'): print(node['op'] + ' details:', json.dumps(node['details']))
