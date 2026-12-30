// 오직 전용 실습 DB에서 Redis 중단 중 한 번만 요청한다. 타임아웃이나 실패를 재시도하지 않는다.
import http from 'k6/http';
import {check} from 'k6';

export const options = {vus:1, iterations:1, maxRedirects:0, thresholds:{checks:['rate==1']}};
export default function(){
  const headers={'X-Visit':'c'.repeat(64),'Content-Type':'application/json'};
  const seats=http.get('http://app:18280/api/seats?show=wave',{headers,timeout:'5s'});
  check(seats,{'좌석표는 조회 가능':r=>r.status===200 && r.json().length===48});
  const hold=http.post('http://app:18280/api/hold',JSON.stringify({
    id:'23000000-0000-4000-8000-000000000001',show:'wave',seats:['C3']
  }),{headers,timeout:'15s',responseCallback:http.expectedStatuses(503)});
  check(hold,{'선점은 503으로 중단':r=>r.status===503});
}
// 검사 개수로 중간에 실행이 중단되지 않았는지도 대조한다.
export function handleSummary({metrics:m}){
  return {stdout:JSON.stringify({requests:m.http_reqs.values.count,passed:m.checks.values.passes})+'\n'};
}
