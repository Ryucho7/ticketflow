// 공개 앱은 HTTPS만 사용한다. 개발 서버에서는 사설 Compose에 직접 연결한다.
export const local=['localhost','127.0.0.1'].includes(location.hostname);
const base=local?'http://127.0.0.1:18280':'https://qufdg3s0ej.execute-api.ap-southeast-2.amazonaws.com';
const key='ticketflow.visit.v1';
function visit(){
    const old=sessionStorage.getItem(key);
    if(old&&/^[a-f0-9]{64}$/.test(old))return old;
    const next=Array.from(crypto.getRandomValues(new Uint8Array(32)),n=>n.toString(16).padStart(2,'0')).join('');
    sessionStorage.setItem(key,next);
    return next;
}
export type Show={id:string,title:string,genre:string,price:number}
export type Place={label:string,state:'FREE'|'HELD'|'PAID',price:number}
export type Ticket={id:string,concert:string,seats:string[],state:string,amount:number,expires:string}
export class Problem extends Error {constructor(public status:number){super('요청 확인 필요')}}
// 연결 실패는 승인 실패를 뜻하지 않는다. 쓰기 요청을 자동으로 반복하지 않는다.
// 공개 예매 탭은 임대가 끝난 뒤 쓰기 요청을 자동으로 재전송하지 않는다.
declare global {
    interface Window { startExperience?:(app:string)=>{connected:Promise<void>,valid:()=>boolean} }
}
export const availability=location.origin==='https://ryucho7.github.io'?window.startExperience?.('ticket'):undefined;
export async function api<T>(path:string,body?:object):Promise<T>{
    if(availability&&!availability.valid())throw new Problem(503);
    const r=await fetch(base+'/api/'+path,{method:body?'POST':'GET',
        headers:{'X-Visit':visit(),...(body?{'Content-Type':'application/json'}:{})},
        credentials:'omit',cache:'no-store',redirect:'error',
        signal:AbortSignal.timeout(10500),body:body?JSON.stringify(body):undefined});
    if(!r.ok)throw new Problem(r.status);
    return r.json();
}
