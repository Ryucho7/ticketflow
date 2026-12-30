"""격리망 프록시를 통해 좌석표를 읽는다. HTTP 클라이언트는 재시도하지 않는다."""
from collections import Counter
import http.client
import json
import secrets
import time
from pathlib import Path

hits = Counter()
errors = 0
# 프록시가 선택한 버전과 실제 응답한 서버를 구분한다.
until = time.monotonic()+180
while not Path('/tmp/done').exists() and time.monotonic() < until:
    conn = http.client.HTTPConnection('router',8080,timeout=3)
    try:
        conn.request('GET','/api/seats?show=dawn',headers={'X-Visit':secrets.token_hex(32)})
        reply = conn.getresponse()
        data = json.loads(reply.read())
        expected = [{'label':'ABCDEF'[i//8]+str(i%8+1),'state':'FREE',
                     'price':60000 if i<24 else 50000} for i in range(48)]
        if reply.status != 200 or data != expected:
            raise ValueError('좌석표 불일치')
        slot = reply.getheader('X-Lab-Slot')
        if ',' in reply.getheader('X-Lab-Servers',''):
            slot='backup'
        hits[slot] += 1
    except Exception:
        errors += 1
    finally:
        conn.close()
    time.sleep(.04)
print(json.dumps(dict(hits=hits,errors=errors,finished=Path('/tmp/done').exists())))
