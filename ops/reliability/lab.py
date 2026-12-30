"""24~27단계 전용 로컬 Docker 내부망. 이미 존재하는 DB와 서버는 대상으로 받지 않는다."""
import datetime
import json
import os
from pathlib import Path
import secrets
import subprocess
import time

ROOT = Path(__file__).resolve().parents[2]
SQL = ROOT / 'src/main/resources/db/migration'
KST = datetime.timezone(datetime.timedelta(hours=9))


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def docker(*args, stdin=None, timeout=90):
    """출력을 제한하고 실패한 변경 명령은 재시도하지 않는다."""
    proc = subprocess.run(['docker', *args], input=stdin, text=True, encoding='utf8',
                          errors='replace', capture_output=True, timeout=timeout)
    if proc.returncode:
        raise RuntimeError(f'{args[0]} 실패 {proc.returncode}: {proc.stderr[-350:]}')
    return proc.stdout.strip()


def until(probe, seconds=75):
    """읽기 전용 준비 확인에만 사용한다."""
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if probe():
            return
        time.sleep(.5)
    raise TimeoutError('준비 시간 초과')


def report(value):
    value['kst'] = datetime.datetime.now(KST).isoformat(timespec='seconds')
    print(json.dumps(value, ensure_ascii=True, indent=2))


class Lab:
    def __enter__(self):
        host = docker('context','inspect','--format','{{.Endpoints.docker.Host}}')
        check(not os.getenv('DOCKER_HOST') and host.startswith(('unix://','npipe://')), '로컬 Docker 필요')
        self.name = 'tf-lab-' + secrets.token_hex(6)
        self.ids = []
        self.network = docker('network','create','--internal',self.name)
        check(docker('network','inspect','-f','{{.Internal}}',self.network)=='true', '격리 필요')
        self.password = secrets.token_hex(22)
        os.environ['TICKET_PASSWORD'] = os.environ['POSTGRES_PASSWORD'] = self.password
        return self

    def start(self, alias, *args):
        cid = docker('run','-d','--pull=never','--network',self.network,'--network-alias',alias,*args)
        self.ids.append(cid)
        return cid

    def postgres(self, alias='db'):
        cid = self.start(alias,'--cpus=2','--memory=1g','-e','POSTGRES_USER=ticket',
                         '-e','POSTGRES_DB=ticket','-e','POSTGRES_PASSWORD','postgres:17-alpine')
        until(lambda: self.ready(cid))
        return cid

    @staticmethod
    def ready(cid):
        try:
            return 'accepting connections' in docker('exec',cid,'pg_isready','-h','127.0.0.1','-U','ticket')
        except RuntimeError:
            return False

    @staticmethod
    def query(cid, sql):
        return docker('exec','-i',cid,'psql','-XqAt','-v','ON_ERROR_STOP=1','-U','ticket','-d','ticket',
                      stdin=sql, timeout=120)

    def spring(self, alias, jar, *env):
        check(jar.is_file(), 'bootJar 경로 확인')
        cid = self.start(alias,'--memory=768m','--cpus=2','-e','BIND=0.0.0.0','-e','TICKET_PASSWORD',
                         '-e','TICKET_DB=jdbc:postgresql://db:5432/ticket','-e','TICKET_REDIS=redis://cache:6379',
                         *env,'-v',str(jar.resolve())+':/app.jar:ro','eclipse-temurin:21-jre-alpine',
                         'java','-Xmx384m','-XX:ActiveProcessorCount=2','-jar','/app.jar')
        until(lambda: 'Started TicketFlow' in docker('logs','--tail','150',cid),100)
        return cid

    def __exit__(self, *args):
        # 정리 대상은 이 실행에서 반환된 컨테이너 ID로 제한한다.
        failures = []
        for cid in reversed(self.ids):
            try:
                docker('rm','-f','-v',cid)
            except RuntimeError:
                failures.append(cid[:12])
        docker('network','rm',self.network)
        check(not failures, '컨테이너 정리 확인 필요')
