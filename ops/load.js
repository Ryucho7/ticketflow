// 로컬 Compose 전용이다. 외부 서버 주소는 입력받지 않고 조회만 측정한다.
import http from 'k6/http';
import {check,sleep} from 'k6';
export const options={vus:8,iterations:240,thresholds:{checks:['rate==1'],http_req_duration:['p(95)<1000']}};
export default function(){
    const r=http.get('http://app:18280/api/seats?show=dawn',{headers:{'X-Visit':'a'.repeat(64)}});
    check(r,{'48석 조회 성공':v=>v.status===200&&v.json().length===48});
    sleep(0.15);
}
