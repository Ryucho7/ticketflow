"""전용 단일 브로커에서 감사 기록 1만 건을 발행하고 그룹 오프셋을 되돌려 대조한다."""
from pathlib import Path
import sys
import time
from lab import Lab, docker, check, report, until


def cli(name, *args, stdin=None):
    # 이번 실행에서 직접 생성한 브로커 ID만 사용한다. 외부 접속 주소는 받지 않는다.
    return docker('exec','-i',broker,'/opt/kafka/bin/kafka-'+name+'.sh',
                  '--bootstrap-server','kafka:9092',*args,stdin=stdin)


def metrics():
    text = docker('exec',app,'wget','-qO-','http://127.0.0.1:18280/actuator/prometheus')
    def counter(key):
        return int(next((float(line.split()[1]) for line in text.splitlines()
                         if line.startswith('ticket_audit_'+key+'_total ')),0))
    return counter('received'),counter('batches')


def verified():
    until(lambda: metrics()[0] >= total)
    received,batches = metrics()
    check(received == total and 0 < batches < total, '소비 건수 또는 묶음 검사 실패')
    # 마지막 오프셋이 DB 반영 뒤 실제로 커밋될 때까지 확인한다.
    def caught_up():
        rows = cli('consumer-groups','--group','ticket-audit','--describe').splitlines()
        return any(row.split()[:6] == ['ticket-audit','ticket-state','0',str(total),str(total),'0']
                   for row in rows)
    until(caught_up,45)
    summary = lab.query(db,"""
        select count(*),count(*) filter (where seq between 1 and 10000
            and state=case when seq%2=0 then 'PAID' else 'HELD' end),
            (select count(*) from audit_rejected where partition_id=0 and offset_id between 10100 and 10102),
            (select count(*) from mock_payment) from processed""")
    check(summary=='10000|10000|3|0', '감사 기록 대조 실패 '+summary)
    return dict(received=received,batches=batches,committed_offset=total,lag=0,
                processed=10000,correct=10000,rejected=3,payments=0)


with Lab() as lab:
    db = lab.postgres()
    lab.start('cache','--memory=128m','redis:7-alpine')
    env = ['NODE_ID=1','PROCESS_ROLES=broker,controller','LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093',
           'ADVERTISED_LISTENERS=PLAINTEXT://kafka:9092','CONTROLLER_LISTENER_NAMES=CONTROLLER',
           'LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT',
           'CONTROLLER_QUORUM_VOTERS=1@kafka:9093','OFFSETS_TOPIC_REPLICATION_FACTOR=1',
           'GROUP_INITIAL_REBALANCE_DELAY_MS=0','HEAP_OPTS=-Xms192m -Xmx384m']
    broker = lab.start('kafka','--memory=1100m','--cpus=2',
                       *[arg for v in env for arg in ('-e','KAFKA_'+v)],'apache/kafka:3.9.1')
    until(lambda:'Kafka Server started' in docker('logs','--tail','100',broker))
    cli('topics','--create','--topic','ticket-state','--partitions','1','--replication-factor','1')
    app = lab.spring('app',Path(sys.argv[1]),'-e','ENABLE_KAFKA=true','-e','KAFKA_HOST=kafka:9092',
                     '-e','SPRING_KAFKA_CONSUMER_AUTO_OFFSET_RESET=earliest')
    # 100개 중복과 서로 다른 형식 오류 3개를 추가한다.
    payload = [str(n)+(','+'PAID' if n%2==0 else ',HELD') for n in range(1,10001)]
    payload += payload[:100] + ['broken','0,UNKNOWN','-1,PAID']
    total = len(payload)
    cli('console-producer','--topic','ticket-state',stdin='\n'.join(payload)+'\n')
    first = verified()
    # 그룹의 소비자를 멈춘 뒤 실험 토픽 한 개에 한해 처음부터 재처리한다.
    docker('stop','--time','35',app)
    def inactive():
        state = cli('consumer-groups','--group','ticket-audit','--describe','--state')
        return any('Empty' in row.split() and row.split()[-1]=='0' for row in state.splitlines())
    until(inactive,80)
    change = cli('consumer-groups','--group','ticket-audit','--topic','ticket-state',
                 '--reset-offsets','--to-earliest','--execute')
    # 일부 Kafka CLI는 표 머리글과 첫 행을 같은 줄에 출력한다. 끝의 네 필드를 정확히 확인한다.
    check(change.split()[-4:]==['ticket-audit','ticket-state','0','0'], '시작 위치 검증 실패')
    docker('start',app)
    def available():
        try:
            return metrics()[0]>0
        except RuntimeError:
            return False
    until(available,100)
    replay = verified()
    report(dict(partitions=1,unique=10000,duplicates=100,invalid=3,first=first,replay=replay))
