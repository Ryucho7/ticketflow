"""로컬 Docker 전용. 원격 주소나 기존 DB를 사용하지 않고 각 버전을 같은 조건으로 측정한다."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import time

HERE=Path(__file__).resolve().parent
KST=datetime.timezone(datetime.timedelta(hours=9))
JAVA=['java','-Xms128m','-Xmx384m','-XX:ActiveProcessorCount=2','-jar','/app.jar']
LEVELS=(10,100,500,1000)


def docker(*args,stdin=None,timeout=60):
    """실패한 요청은 자동 재시도하지 않는다. k6 출력과 비밀값이 섞이지 않게 한다."""
    row=subprocess.run(['docker',*args],input=stdin,text=True,capture_output=True,timeout=timeout)
    if row.returncode:
        if args[0]=='run' and 'grafana/k6:1.0.0' in args:
            print(row.stdout[-550:],row.stderr[-260:],flush=True)
        raise RuntimeError('docker '+args[0]+' failed '+str(row.returncode))
    return row.stdout.strip()


def wait_ready(check):
    for _ in range(75):
        try:
            if check():
                return
        except RuntimeError:
            pass
        time.sleep(1)
    raise RuntimeError('기동 시간 초과')


def run(jars, output, rounds, race=False):
    if os.getenv('DOCKER_HOST') or not docker('context','inspect','--format','{{.Endpoints.docker.Host}}').startswith(('unix://','npipe://')):
        raise RuntimeError('로컬 Docker만 사용하세요.')
    # 사전에 확보한 이미지로 네트워크를 격리한다. 호스트 포트를 열지 않는다.
    output.mkdir(parents=True,exist_ok=False)
    network='seats22-'+secrets.token_hex(6)
    owned=[]
    password=secrets.token_hex(24)
    os.environ['TICKET_PASSWORD']=os.environ['POSTGRES_PASSWORD']=password
    created=docker('network','create','--internal',network)
    def start(alias,*args):
        cid=docker('run','-d','--pull=never','--network',network,'--network-alias',alias,*args)
        owned.append(cid)
        return cid
    def query(sql):
        return docker('exec','-i',db,'psql','-qAt','-v','ON_ERROR_STOP=1','-U','ticket','-d','ticket',stdin=sql)
    def cpu(cid):
        line=docker('exec',cid,'cat','/sys/fs/cgroup/cpu.stat')
        return int(dict(r.split() for r in line.splitlines())['usage_usec'])
    def load(level,warm=False):
        raw=docker('run','--rm','--pull=never','--network',network,'--cpus=4','--memory=1600m',
                   '-e','K6_NO_USAGE_REPORT=true','-e','K6_NO_COLOR=true',
                   '-e','SEAT_VUS='+str(level),'-e','WARM='+('yes' if warm else 'no'),
                   '-v',str(HERE/'seats.js')+':/test.js:ro','grafana/k6:1.0.0',
                   'run','--quiet','/test.js',timeout=90)
        result=json.loads(raw)
        if (result['invalid'] or result['failures'] or result['requests']!=result['completed']
            or result['dropped'] or result['requests']<level):
            raise RuntimeError('검증 실패 또는 미완료 요청')
        return result
    try:
        if docker('network','inspect','-f','{{.Internal}}',created)!='true':
            raise RuntimeError('내부망 확인 실패')
        db=start('db','--cpus=1','--memory=512m','-e','POSTGRES_USER=ticket','-e','POSTGRES_DB=ticket',
                 '-e','POSTGRES_PASSWORD','--tmpfs','/var/lib/postgresql/data:rw,size=300m',
                 'postgres:17-alpine','postgres','-c','shared_preload_libraries=pg_stat_statements')
        start('cache','--memory=128m','--cpus=0.5','redis:7-alpine')
        wait_ready(lambda:'accepting connections' in docker('exec',db,'pg_isready','-h','127.0.0.1','-U','ticket'))
        query('CREATE EXTENSION pg_stat_statements;')
        seeded=False
        for n in range(rounds):
            # 실행 순서로 인한 영향을 줄이기 위해 두 번째 라운드에서 순서를 뒤집는다.
            for label,jar in (jars if n%2==0 else reversed(jars)):
                app=start('app','--memory=768m','--cpus=2','-e','BIND=0.0.0.0','-e','TICKET_PASSWORD',
                          '-e','TICKET_DB=jdbc:postgresql://db:5432/ticket','-e','TICKET_REDIS=redis://cache:6379',
                          '-v',str(jar)+':/app.jar:ro','eclipse-temurin:21-jre-alpine',*JAVA)
                wait_ready(lambda:'Started ' in docker('logs','--tail','80',app))
                if race:
                    # 선점은 조회 부하와 분리한다. 응답과 DB의 좌석·이벤트를 모두 확인한다.
                    raw=docker('run','--rm','--pull=never','--network',network,'--cpus=2','--memory=512m',
                               '-e','K6_NO_USAGE_REPORT=true','-e','K6_NO_COLOR=true',
                               '-v',str(HERE/'race.js')+':/test.js:ro','grafana/k6:1.0.0',
                               'run','--quiet','/test.js')
                    counts=json.loads(raw)
                    if counts!={'attempts':40,'held':1,'conflicts':39,'valid':40}:
                        raise RuntimeError('선점 응답 불일치')
                    audit=query("""SELECT (SELECT count(*) FROM booking),
                              (SELECT count(*) FROM outbox),
                              (SELECT count(*) FROM mock_payment),
                              (SELECT count(*) FROM seat WHERE booking IS NOT NULL),
                              (SELECT count(*) FROM seat s JOIN booking b ON s.booking=b.id
                               JOIN outbox o ON o.booking=b.id AND o.state='HELD'
                               WHERE s.concert='wave' AND s.label='C3' AND b.state='HELD'
                               AND b.concert=s.concert AND b.labels=s.label AND b.amount=55000)""")
                    if audit!='1|1|0|1|1':
                        raise RuntimeError('선점 DB 대조 실패 '+audit)
                    counts.update(bookings=1,events=1,payments=0,assigned=1,matched=1,
                                  kst=datetime.datetime.now(KST).isoformat(timespec='seconds'))
                    (output/'race.json').write_text(json.dumps(counts,indent=2),encoding='utf8')
                    print(counts,flush=True)
                    return
                if not seeded:
                    query((HERE/'seed.sql').read_text(encoding='utf8'))
                    seeded=True
                print(label,n+1,'warmup',flush=True)
                load(100,True)
                for level in LEVELS:
                    query('SELECT pg_stat_statements_reset();')
                    start_cpu=cpu(app)
                    result=load(level)
                    used=cpu(app)-start_cpu
                    # 호출 수와 실행 시간을 DB에서 직접 대조한다. 연결 대기 시간은 여기 포함되지 않는다.
                    db_info=query("""SELECT coalesce(sum(calls),0),coalesce(sum(rows),0),coalesce(sum(total_exec_time),0)
                                    FROM pg_stat_statements WHERE query ILIKE '%from seat s left join booking b%'""")
                    calls,rows,ms=db_info.split('|')
                    if int(calls)!=result['requests'] or int(rows)!=48*int(calls):
                        raise RuntimeError('DB 조회 횟수 불일치 '+db_info+' '+str(result['requests']))
                    result.update(phase=label,round=n+1,sql_calls=int(calls),sql_rows=int(rows),
                                  db_ms=float(ms)/int(calls),cpu_ms=used/1000/int(calls),
                                  kst=datetime.datetime.now(KST).isoformat(timespec='seconds'))
                    file=output/f'{label}-{n+1}-{level}.json'
                    file.write_text(json.dumps(result,indent=2),encoding='utf8')
                    print(label,n+1,level,'rps %.1f p95 %.1f p99 %.1f SQL %.3f CPU %.3f' %
                         (result['rps'],result['p95'],result['p99'],result['db_ms'],result['cpu_ms']),flush=True)
                docker('rm','-f',app)
                owned.remove(app)
    finally:
        # 이번 실행이 만든 컨테이너 ID와 네트워크만 정리한다.
        for cid in reversed(owned):
            docker('rm','-f','-v',cid)
        docker('network','rm',created)


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('before',type=Path)
    parser.add_argument('after',type=Path)
    parser.add_argument('out',type=Path)
    parser.add_argument('--rounds',type=int,choices=[1,2,3],default=2)
    parser.add_argument('--race',action='store_true',help='개선본에서 40명 단일 좌석 경쟁만 검증')
    args=parser.parse_args()
    pairs=[('before',args.before.resolve()),('after',args.after.resolve())]
    for label,jar in pairs:
        print(label,hashlib.sha256(jar.read_bytes()).hexdigest()[:12],flush=True)
    if args.race:
        run(pairs[1:],args.out,1,race=True)
    else:
        run(pairs,args.out,args.rounds)
