# 두 파드에 동일 좌석을 요청한다. 개인 키나 예약 번호는 출력하지 않는다.
import concurrent.futures,json,secrets,subprocess,uuid
# 잘못된 클러스터로 요청을 보내지 않도록 모든 명령에 같은 컨텍스트를 고정한다.
context = "kind-ryucho7-ticket"
if subprocess.check_output(["kubectl","config","current-context"],text=True).strip() != context:
    raise SystemExit("전용 kind-ryucho7-ticket 컨텍스트에서만 실행하세요.")
def k(*args):
    return subprocess.check_output(["kubectl","--context",context,"-n","ticketflow",*args],text=True)
pods=k("get","pods","-l","part=app","-o","jsonpath={.items[*].metadata.name}").split()
if len(pods)!=2: raise SystemExit("앱 파드 2개가 필요합니다.")
def hold(pod):
    req=dict(show="moon",id=str(uuid.uuid4()),seats=["B6"])
    p=subprocess.run(["kubectl","--context",context,"-n","ticketflow","exec",pod,"--","wget","-qO-","--header","X-Visit: "+secrets.token_hex(32),"--header","Content-Type: application/json","--post-data",json.dumps(req),"http://localhost:18280/api/hold"],capture_output=True,text=True)
    return 'won' if p.returncode==0 and json.loads(p.stdout)['state']=='HELD' else ('conflict' if '409' in p.stderr else 'fail')
with concurrent.futures.ThreadPoolExecutor(2) as pool:
    results=sorted(pool.map(hold,pods))
    print(results)
    if results!=['conflict','won']:
        raise SystemExit("좌석 상태와 파드 상태를 확인하세요. 자동 재시도하지 않습니다.")
