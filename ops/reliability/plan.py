"""동일한 30만 건에서 Dispatch.reconcile의 만료 조회 계획과 결과를 비교한다."""
import json
import statistics
from lab import Lab, SQL, check, report

QUERY = """select id from booking where state in ('HELD','PAYING','PAID') and expires<=now()
           order by expires limit 100"""

# 활성 10%, 만료 시각은 서로 다르다. 측정 도중 경계가 바뀌지 않도록 과거와 미래를 분리한다.
SEED = """
insert into booking(id,owner,concert,labels,amount,state,expires)
select md5(i::text)::uuid,repeat('a',64),'dawn','A1',60000,
       case when i%10=0 then (array['HELD','PAYING','PAID'])[1+i%3] else 'EXPIRED' end,
       timestamptz '2020-01-01 00:00:00+09' + i * interval '1 second'
       + case when i>180000 then interval '80 years' else interval '0' end
from generate_series(1,300000) i;
vacuum analyze booking;
"""


def measure(db, query):
    """한 번 예열 뒤 일곱 번 실행하고 시간 중앙값과 루트 버퍼 참조를 보존한다."""
    runs = []
    for _ in range(8):
        result = json.loads(query(db, 'explain (analyze,buffers,format json) '+QUERY))[0]
        plan = result['Plan']
        nodes = []
        def walk(node):
            nodes.append(node['Node Type'] + ' ' + node.get('Index Name',''))
            for child in node.get('Plans',[]):
                walk(child)
        walk(plan)
        runs.append(dict(ms=result['Execution Time'], buffers=plan['Shared Hit Blocks']+plan['Shared Read Blocks']))
    runs = runs[1:]
    return dict(nodes=[n.strip() for n in nodes], runs=runs,
                median_ms=statistics.median(x['ms'] for x in runs),
                median_buffers=statistics.median(x['buffers'] for x in runs))


with Lab() as lab:
    db = lab.postgres()
    lab.query(db, (SQL/'V1__ticket.sql').read_text(encoding='utf8')+'\n'+SEED)
    original = lab.query(db, QUERY)
    before = measure(db,lab.query)
    lab.query(db,(SQL/'V2__booking_active_expiry.sql').read_text(encoding='utf8'))
    after = measure(db,lab.query)
    check(len(original.splitlines())==100 and original==lab.query(db,QUERY), '반환 ID 또는 순서 불일치')
    check(any('booking_active_expiry' in n for n in after['nodes']), '실행계획 확인 필요')
    size = int(lab.query(db,"select pg_relation_size('booking_active_expiry')"))
    report(dict(rows=300000,active=30000,due=18000,same_ids_in_order=100,index_bytes=size,before=before,after=after))
