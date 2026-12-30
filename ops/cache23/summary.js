// 외부 URL은 받지 않는다. 한 사람은 응답을 검증한 뒤 150ms 쉬고 다시 조회한다.
import http from 'k6/http';
import {check, sleep} from 'k6';

const warm = __ENV.WARM === 'yes';
export const options = {
  scenarios: {summary: {executor:'constant-vus', vus:warm ? 50 : 500,
    duration:warm ? '6s' : '12s', gracefulStop:'8s'}},
  maxRedirects:0,
  thresholds:{checks:['rate==1'], http_req_failed:['rate==0']},
  summaryTrendStats:['med','p(95)','p(99)','max'],
};

// A1 선점, F8 결제 완료를 포함한 고정 데이터다. 방문자 정보가 들어가면 실패한다.
const expected = JSON.stringify([
  {show:'dawn',free:46,total:48},
  {show:'moon',free:48,total:48},
  {show:'wave',free:48,total:48},
]);
export default function(){
  const res = http.get('http://app:18280/api/availability', {
    headers:{'X-Visit':__VU.toString(16).padStart(64,'0')}, timeout:'5s',
  });
  check(res, {'세 공연의 집계와 응답 필드 일치':r=>{
    if(r.status!==200 || r.headers['Cache-Control']!=='no-store') return false;
    // JSON 객체의 키 순서는 의미가 없으므로 순서에 의존하지 않고 필드별로 비교한다.
    const body=JSON.parse(r.body);
    return Object.keys(body).length===2 && Number.isInteger(body.sampledAtMs) &&
      Array.isArray(body.shows) && body.shows.length===3 &&
      body.shows.every(row=>Object.keys(row).length===3) &&
      JSON.stringify(body.shows.map(({show,free,total})=>({show,free,total})))===expected;
  }});
  sleep(0.15);
}

// 응답 시간과 완료 수만 기록한다. 원문과 헤더는 저장하지 않는다.
export function handleSummary({metrics:m}){
  const ms=m.http_req_duration.values;
  return {stdout:JSON.stringify({
    requests:m.http_reqs.values.count,completed:m.iterations.values.count,
    valid:m.checks.values.passes,invalid:m.checks.values.fails,
    failures:m.http_req_failed.values.passes,rps:m.http_reqs.values.rate,
    median:ms.med,p95:ms['p(95)'],p99:ms['p(99)'],max:ms.max
  })+'\n'};
}
