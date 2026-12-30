// 매번 새로 만든 로컬 DB에서만 실행한다. 같은 좌석에 한 번씩 요청하고 결제는 호출하지 않는다.
import http from 'k6/http';
import {check} from 'k6';
import {Counter} from 'k6/metrics';

const held = new Counter('held_count');
const busy = new Counter('busy_count');
export const options = {
  scenarios: {race: {executor: 'per-vu-iterations', vus: 40, iterations: 1, maxDuration: '15s'}},
  maxRedirects: 0,
  thresholds: {held_count:['count==1'], busy_count:['count==39'], checks:['rate==1'], http_req_failed:['rate==0']},
};

export default function(){
  // 요청 번호와 방문자는 서로 달라야 한다. 같은 요청을 반복하면 멱등성 검사가 된다.
  const n = __VU.toString(16);
  const id = '10000000-0000-4000-8000-' + n.padStart(12,'0');
  const reply = http.post('http://app:18280/api/hold', JSON.stringify({show:'wave',id,seats:['C3']}),{
    headers:{'X-Visit':n.padStart(64,'0'),'Content-Type':'application/json'},
    timeout:'8s', responseCallback:http.expectedStatuses(200,409),
  });
  held.add(Number(reply.status===200));
  busy.add(Number(reply.status===409));
  check(reply, {'충돌 또는 올바른 선점 결과': r=>{
    if (r.status===409) return true;
    if (r.status!==200) return false;
    const ticket=r.json();
    return ticket.id===id && ticket.state==='HELD' && ticket.concert==='wave' &&
      ticket.amount===55000 && JSON.stringify(ticket.seats)==='["C3"]';
  }});
}

// 본문과 방문 키는 기록하지 않는다.
export function handleSummary({metrics:m}){
  return {stdout:JSON.stringify({
    attempts:m.http_reqs.values.count, held:m.held_count.values.count,
    conflicts:m.busy_count.values.count, valid:m.checks.values.passes
  })+'\n'};
}
