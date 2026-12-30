// 외부 주소를 입력받지 않는다. 전용 내부망에서 읽기만 수행한다.
import http from 'k6/http';
import {check, sleep} from 'k6';

const count = Number(__ENV.SEAT_VUS);
if (![10, 100, 500, 1000].includes(count)) throw Error('단계 범위 확인');
export const options = {
  scenarios: { seats: {executor: 'constant-vus', vus: count, duration: __ENV.WARM === 'yes' ? '18s' : '12s', gracefulStop: '8s'} },
  maxRedirects: 0,
  thresholds: {checks:['rate==1'], http_req_failed:['rate==0']},
  summaryTrendStats: ['avg','med','p(95)','p(99)','max'],
};
// 비교 데이터는 고정한다. 예약 번호와 소유자가 섞인 응답, 순서·금액·상태 변화를 모두 감지한다.
const expected = JSON.stringify(Array.from({length:48}, (_,i) => ({
  label: 'ABCDEF'[Math.floor(i/8)] + String(i%8+1),
  state: i===0 ? 'HELD' : i===47 ? 'PAID' : 'FREE',
  price: i<24 ? 60000 : 50000,
})));
export default function(){
  const reply=http.get('http://app:18280/api/seats?show=dawn',{
    headers:{'X-Visit':__VU.toString(16).padStart(64,'0')}, timeout:'5s',
  });
  check(reply, {'상태 코드 및 48석 전체 응답 일치':r=>r.status===200 && r.body===expected});
  sleep(0.15);
}

// 전체 요청 중 성공률과 지연 분포를 보존한다. 개별 응답과 방문 키는 저장하지 않는다.
export function handleSummary(data) {
  const m=data.metrics, latency=m.http_req_duration.values;
  return {stdout:JSON.stringify({
    vus:count, seconds:data.state.testRunDurationMs/1000, requests:m.http_reqs.values.count,
    rps:m.http_reqs.values.rate, failures:m.http_req_failed.values.passes,
    invalid:m.checks.values.fails, median:latency.med, p95:latency['p(95)'],
    p99:latency['p(99)'], max:latency.max,
    completed:m.iterations.values.count, dropped:m.dropped_iterations?.values.count || 0
  })+'\n'};
}
