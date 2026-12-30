"""22단계 로컬 격리 환경에서 캐시 전후와 Redis 중단·복구를 순서대로 검증한다."""
import argparse
import datetime
import json
import os
from pathlib import Path
import re
import secrets
import sys
import time

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parent / 'load22'))
from run import docker, wait_ready, JAVA, KST


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def lab(jar, output):
    """외부 주소나 운영 컨테이너 이름을 받지 않는다. 이 실행이 만든 ID만 조작한다."""
    host = docker('context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
    require(not os.getenv('DOCKER_HOST') and host.startswith(('unix://', 'npipe://')), '로컬 Docker만 허용')
    require(jar.is_file(), 'bootJar 경로 확인')
    output.mkdir(parents=True, exist_ok=False)
    os.environ['TICKET_PASSWORD'] = os.environ['POSTGRES_PASSWORD'] = secrets.token_hex(24)
    network = 'summary23-' + secrets.token_hex(6)
    owned = []
    created = docker('network', 'create', '--internal', network)

    def start(alias, *args):
        cid = docker('run', '-d', '--pull=never', '--network', network, '--network-alias', alias, *args)
        owned.append(cid)
        return cid

    def sql(statement):
        return docker('exec', '-i', db, 'psql', '-qAt', '-v', 'ON_ERROR_STOP=1', '-U', 'ticket',
                      '-d', 'ticket', stdin=statement)

    def spring(enabled):
        cid = start('app', '--memory=768m', '--cpus=2', '-e', 'BIND=0.0.0.0', '-e', 'TICKET_PASSWORD',
                    '-e', 'TICKET_DB=jdbc:postgresql://db:5432/ticket', '-e', 'TICKET_REDIS=redis://cache:6379',
                    '-e', 'TICKET_SUMMARYCACHE=' + enabled, '-v', str(jar) + ':/app.jar:ro',
                    'eclipse-temurin:21-jre-alpine', *JAVA)
        wait_ready(lambda: 'Started ' in docker('logs', '--tail', '80', cid))
        return cid

    def k6(script='summary.js', warm=False):
        raw = docker('run', '--rm', '--pull=never', '--network', network, '--cpus=4', '--memory=1600m',
                     '-e', 'K6_NO_USAGE_REPORT=true', '-e', 'K6_NO_COLOR=true',
                     '-e', 'WARM=' + ('yes' if warm else 'no'), '-v', str(HERE/script) + ':/test.js:ro',
                     'grafana/k6:1.0.0', 'run', '--quiet', '/test.js', timeout=80)
        return json.loads(raw)

    def metrics():
        # 18단계부터 쓰던 앱 내부 Prometheus 경로에서 고정된 집계 카운터만 가져온다.
        raw = docker('exec', app, 'wget', '-qO-', 'http://127.0.0.1:18280/actuator/prometheus')
        return {k: int(float(v)) for k,v in re.findall(
            r'ticket_summary_cache_total\{result="([a-z]+)",?\} ([\d.eE+\-]+)', raw)}

    def report(stage):
        sql('select pg_stat_statements_reset();')
        before = metrics()
        result = k6()
        after = metrics()
        delta = {k: after[k] - before.get(k, 0) for k in sorted(after)}
        n = result['requests']
        require(n >= 500 and result['completed'] == result['valid'] == n and
                not result['invalid'] and not result['failures'], '조회 검증 실패')
        calls = int(sql("""select coalesce(sum(calls),0) from pg_stat_statements
                           where query ilike '%as free_seats%from seat group by concert%'"""))
        print(stage, n, calls, delta, flush=True)
        require(calls == delta.get('db') and n == sum(delta.get(k, 0) for k in ('local','redis','db')),
                'DB·캐시·요청 수 불일치')
        if stage == 'direct':
            require(n == calls, '캐시 끄기 실패')
        elif stage == 'offline':
            require(0 < calls < n and delta.get('error',0) > 0 and delta.get('bypass',0) > 0
                    and not delta.get('redis'), '장애 우회 미검증')
        else:
            require(0 < calls < n and delta.get('redis',0) > 0 and delta.get('store',0) > 0
                    and not delta.get('error'), '정상 캐시 미검증')
        result.update(stage=stage, sql_calls=calls, cache=delta,
                      kst=datetime.datetime.now(KST).isoformat(timespec='seconds'))
        (output / (stage+'.json')).write_text(json.dumps(result, indent=2), encoding='utf8')

    try:
        require(docker('network','inspect','-f','{{.Internal}}',created) == 'true', '격리 확인 실패')
        db = start('db','--cpus=1','--memory=512m','-e','POSTGRES_USER=ticket','-e','POSTGRES_DB=ticket',
                   '-e','POSTGRES_PASSWORD','--tmpfs','/var/lib/postgresql/data:rw,size=300m',
                   'postgres:17-alpine','postgres','-c','shared_preload_libraries=pg_stat_statements')
        cache = start('cache','--memory=128m','--cpus=0.5','redis:7-alpine')
        wait_ready(lambda: 'accepting connections' in docker('exec', db, 'pg_isready', '-h','127.0.0.1','-U','ticket'))
        sql('create extension pg_stat_statements;')
        app = spring('false')
        sql((HERE.parent/'load22'/'seed.sql').read_text(encoding='utf8'))
        k6(warm=True)
        report('direct')
        docker('rm','-f',app)
        owned.remove(app)
        app = spring('true')
        k6(warm=True)
        report('healthy')

        # 22단계의 선점·결제 상태는 그대로 두고, 실습용 Redis 한 개만 중단한다.
        docker('stop','--time','5',cache)
        require(docker('inspect','-f','{{.State.Running}}',cache) == 'false','Redis 중단 불확실')
        time.sleep(0.35)
        report('offline')
        probe = k6('hold.js')
        require(probe == {'requests':2, 'passed':2}, '중단 중 좌석 조회 또는 선점 응답 불일치')
        check = sql("""select (select count(*) from booking), (select count(*) from outbox),
                       (select count(*) from mock_payment), (select count(*) from seat where booking is not null)""")
        require(check == '2|0|0|2', '선점·이벤트·결제 상태 변경 감지')
        proof = dict(seats_status=200, hold_status=503, bookings=2, events=0, payments=0, assigned=2)
        (output/'guard.json').write_text(json.dumps(proof,indent=2),encoding='utf8')

        # 앱은 재시작하지 않는다. 재연결 후 Redis에 저장하고 다시 읽는지 두 지표로 검증한다.
        docker('start',cache)
        wait_ready(lambda: docker('exec',cache,'redis-cli','ping') == 'PONG')
        k6(warm=True)
        report('recovered')
    finally:
        for cid in reversed(owned):
            docker('rm','-f','-v',cid)
        docker('network','rm',created)


if __name__ == '__main__':
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument('jar', type=Path)
    args.add_argument('output', type=Path)
    options = args.parse_args()
    lab(options.jar.resolve(), options.output)
