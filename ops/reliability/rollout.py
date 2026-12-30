"""로컬 내부망 블루·그린 교체 및 자동 복귀 검사. 기존 AWS 서버에 중단 명령을 보내지 않는다."""
from pathlib import Path
import sys
import json
import secrets
import time
from lab import Lab, docker, check, report, until


def switch(slot):
    # 예약·결제는 이 실험용 프록시에서 허용하지 않는다. GET 좌석표만 대체 서버로 전달한다.
    check(slot in ('blue','green'), '버전 확인')
    fallback = 'server blue:18280 backup;' if slot=='green' else ''
    config = f"""
    upstream ticket {{
        server {slot}:18280 max_fails=1 fail_timeout=3s;
        {fallback}
    }}
    server {{
        listen 8080;
        location = /api/seats {{
            limit_except GET {{ deny all; }}
            proxy_connect_timeout 500ms;
            proxy_read_timeout 2s;
            proxy_next_upstream error timeout http_502 http_503 http_504;
            proxy_next_upstream_tries 2;
            proxy_pass http://ticket;
            add_header X-Lab-Slot {slot} always;
            add_header X-Lab-Servers $upstream_addr always;
        }}
        location / {{ return 404; }}
    }}
    """
    docker('exec','-i',router,'sh','-ec',
           'cat > /etc/nginx/conf.d/default.conf && nginx -t && nginx -s reload',stdin=config)
    until(lambda: routed(slot),15)


def routed(slot):
    # 8080에서 선택한 설정과 실제 좌석의 응답을 함께 확인한다.
    try:
        value = docker('exec',router,'wget','-qO-','--header','X-Visit: '+secrets.token_hex(32),
                       'http://127.0.0.1:8080/api/seats?show=dawn')
        return len(json.loads(value))==48 and docker('exec',router,'sh','-c',
            "wget -S -O /dev/null --header 'X-Visit: "+secrets.token_hex(32)+
            "' 'http://127.0.0.1:8080/api/seats?show=dawn' 2>&1 | grep -i 'X-Lab-Slot: "+slot+"'")!=''
    except (RuntimeError, ValueError):
        return False


def ready(slot):
    # 백업에서 200을 반환하더라도 후보 앱 자체가 살아 있는지 독립적으로 검사한다.
    try:
        reply = docker('exec',router,'wget','-T','2','-qO-','--header','X-Visit: '+secrets.token_hex(32),
                       f'http://{slot}:18280/api/seats?show=dawn',timeout=6)
        data = json.loads(reply)
        return len(data)==48 and data[0]==dict(label='A1',state='FREE',price=60000)
    except (RuntimeError,ValueError,IndexError,KeyError):
        return False


def guard():
    # 실제 실패를 확인하면 후보로 새 요청을 보내지 않도록 기존 설정을 복원한다.
    if ready('green'):
        return 'green'
    check(ready('blue'), '기존 버전도 응답하지 않음')
    switch('blue')
    return 'blue'


with Lab() as lab:
    db = lab.postgres()
    lab.start('cache','--memory=128m','redis:7-alpine')
    blue = lab.spring('blue',Path(sys.argv[1]))
    router = lab.start('router','--memory=128m','nginx:alpine')
    switch('blue')
    reader = lab.start('reader','--memory=128m','-v',str(Path(__file__).with_name('reader.py').resolve())+
                       ':/reader.py:ro','python:3.12-slim','python','-B','/reader.py')
    time.sleep(1)
    green = lab.spring('green',Path(sys.argv[2]))
    check(ready('green'), '후보 준비 실패, 기존 버전 유지')
    switch('green')
    time.sleep(2)
    check(guard()=='green', '정상 전환 실패')
    # 로컬에서 생성한 후보 한 대만 종료한다. 프록시는 읽기를 기존 버전으로 우회한다.
    docker('kill',green)
    started = time.monotonic()
    slot = guard()
    elapsed = round((time.monotonic()-started)*1000)
    check(slot=='blue' and routed('blue'), '자동 복귀 실패')
    time.sleep(1)
    docker('exec',reader,'touch','/tmp/done')
    check(docker('wait',reader)=='0','연속 조회 프로세스 실패')
    result = json.loads(docker('logs',reader))
    check(result['finished'] and not result['errors'] and
          all(result['hits'].get(k,0)>0 for k in ('blue','green')), '무중단 조회 검증 실패 '+str(result))
    check(lab.query(db,'select count(*) from booking')=='0', '예약 변경 감지')
    report(dict(**result,rollback_ms=elapsed,final=slot,bookings=0))
