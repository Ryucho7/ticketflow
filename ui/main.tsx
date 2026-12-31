// 공연 목록, 좌석도, 예매표를 하나의 선택 상태로 묶는다. 금액과 점유의 최종 판단은 서버가 한다.
import {useState,useEffect,useRef} from 'react';
import {createRoot} from 'react-dom/client';
import {Client} from '@stomp/stompjs';
import {api,availability,local,Place,Problem,Show,Ticket} from './api';
import './theme.css';

const won=(n:number)=>n.toLocaleString('ko-KR')+'원';
const active=(t:Ticket)=>['HELD','PAYING','PAID'].includes(t.state);
const names:Record<string,string>={HELD:'좌석 선점',PAYING:'승인 확인 중',PAID:'예매 완료',DECLINED:'모의 승인 거절',EXPIRED:'체험 만료',CANCELLED:'취소 완료'};
const stamp=(s:string)=>new Date(s).toLocaleTimeString('ko-KR',{timeZone:'Asia/Seoul',hour12:false});
const two=(n:number)=>String(n).padStart(2,'0');

// 가상 공연을 구분하는 작은 판화 세 장. 날짜와 공연은 모두 체험용이다.
function Art({kind}:{kind:string}){
 return <svg className="art" viewBox="0 0 92 106" aria-hidden="true">
 {kind==='dawn'?<><rect width="92" height="106" fill="#163e39"/><circle cx="54" cy="42" r="30" fill="#ffb767"/>
 {Array.from({length:9},(_,i)=><path key={i} d={`M${4+i*10} 107 Q${22+i*9} ${83-i*5} ${-32+i*14} ${25+i%3*12} Q${41+i*7} 73 ${13+i*10} 107`} fill={i%2?'#9bcd89':'#44a57f'}/>)}</>:
 kind==='wave'?<><rect width="92" height="106" fill="#f68b5c"/><circle cx="49" cy="38" r="24" fill="#fff0b8"/>
 {Array.from({length:9},(_,i)=><path key={i} d={`M-4 ${38+i*8} q24 24 50 2 t50 0 v80 h-100`} fill={['#24518d','#96c8ef','#112f57'][i%3]}/>)}</>:
 <><rect width="92" height="106" fill="#283255"/><circle cx="54" cy="38" r="26" fill="#ffe5b8"/><circle cx="43" cy="27" r="24" fill="#283255"/><path d="M0 106V50L45 85L92 61V106" fill="#b69fc8"/><path d="M0 106V92L53 61L92 88V106" fill="#6579aa"/><path d="M28 106Q75 88 52 73Q84 85 62 106" fill="#ffe5b8"/></>}
 </svg>
}
function App(){
 const [shows,setShows]=useState<Show[]>([]),[search,setSearch]=useState('');
 const [show,setShow]=useState('dawn'),[places,setPlaces]=useState<Place[]>([]),[picked,setPicked]=useState<string[]>([]);
 const [history,setHistory]=useState<Ticket[]>([]),[busy,setBusy]=useState(false),[notice,note]=useState('좌석을 확인하고 있어요.');
 const [rank,setRank]=useState(0),[now,setNow]=useState(Date.now()),[fail,setFail]=useState(false);
 const [fresh,setFresh]=useState(false),[uncertain,setUncertain]=useState(false),[updated,setUpdated]=useState('');
 const epoch=useRef(0),lock=useRef(false),selected=useRef(show),attempt=useRef('');
 const current=history.find(active);
 const concert=shows.find(x=>x.id===show);
 const labels=current?.seats??picked;
 const rest=current?Math.max(0,Math.ceil((Date.parse(current.expires)-now)/1000)):0;
 const total=current?.amount??places.filter(s=>picked.includes(s.label)).reduce((n,s)=>n+s.price,0);
 const frozen=busy||uncertain||!!current||!!rank||!fresh;
 // 5초 뒤 도착한 이전 공연의 응답은 현재 선택을 덮지 않는다.
 async function refresh(full=true){
    if(lock.current)return;
    const mark=++epoch.current,scope=selected.current;
    try{
        const [map,mine]=await Promise.all([api<Place[]>('seats?show='+scope),full?api<Ticket[]>('mine'):Promise.resolve(null)]);
        if(mark!==epoch.current)return;
        if(mine){
            setHistory(mine);
            const t=mine.find(active);
            if(t){
                setUncertain(false);setPicked([]);setRank(0);
                if(t.concert!==scope){switchShow(t.concert);return;}
            }
            if(attempt.current && mine.some(t=>t.id===attempt.current))setUncertain(false);
        }
        setPlaces(map);setFresh(true);setUpdated(stamp(new Date().toISOString()));
        if(!current&&picked.some(label=>map.some(s=>s.label===label&&s.state!=='FREE'))){
            setPicked(old=>old.filter(label=>map.some(s=>s.label===label&&s.state==='FREE')));
            note('다른 분이 먼저 고른 좌석을 제외했어요.');
        }else note(old=>old==='좌석을 확인하고 있어요.'||old.startsWith('조회 연결')?'':old);
    }catch{if(mark===epoch.current){setFresh(false);note('조회 연결이 끊겼어요. 잠시 후 다시 조회하세요.');}}
 }
 function switchShow(id:string){
    epoch.current++;selected.current=id;setShow(id);setPlaces([]);setFresh(false);
    setRank(0);setPicked([]);setFail(false);note('좌석을 확인하고 있어요.');
 }
 useEffect(()=>{
    const timer=setInterval(()=>setNow(Date.now()),1000);
    return ()=>clearInterval(timer);
 },[]);
 // 검색 결과는 서버에서 자동완성한다. 검색 요청이 뒤집혀도 마지막 입력만 적용한다.
 useEffect(()=>{
    let valid=true;
    const handle=setTimeout(()=>api<Show[]>('shows?search='+encodeURIComponent(search.trim()))
        .then(data=>{if(valid)setShows(data)}).catch(()=>{if(valid)note('공연 목록을 가져오지 못했어요. 다시 조회하세요.')}),240);
    return ()=>{valid=false;clearTimeout(handle)};
 },[search]);
 useEffect(()=>{refresh()},[show]);
 // 사설 개발망에서는 STOMP 신호를 구독한다. 공개 HTTPS에서는 화면이 보일 때만 상태를 재조회한다.
 useEffect(()=>{
    let client:Client|undefined;
    if(local){
        client=new Client({brokerURL:'ws://127.0.0.1:18280/live',reconnectDelay:4000});
        client.onConnect=()=>client?.subscribe('/topic/seats',m=>{if(m.body===selected.current)refresh()});
        client.activate();
    }
    const timer=setInterval(()=>{if(!document.hidden)refresh(!!current||uncertain)},local?15000:8000);
    const visible=()=>{if(!document.hidden)refresh()};
    document.addEventListener('visibilitychange',visible);
    return ()=>{clearInterval(timer);document.removeEventListener('visibilitychange',visible);void client?.deactivate()};
 },[show,current?.state,uncertain,picked.join(',')]);
 useEffect(()=>{if(current&&rest===0)refresh()},[current?.id,rest===0]);
 // 진입 순번은 한 번 발급받아 유지한다. 빈자리가 생겨도 좌석 쓰기는 본인이 다시 누른다.
 useEffect(()=>{
    if(!rank)return;
    const timer=setInterval(async()=>{
        if(document.hidden||lock.current)return;
        try{
            const {rank:n}=await api<{rank:number}>('enter',{show});
            setRank(n);
            if(!n){note('입장할 수 있어요. 좌석을 확인하고 선점하세요.');refresh();}
        }catch{note('대기 순번을 다시 확인하고 있어요.')}
    },4000);
    return ()=>clearInterval(timer);
 },[rank,show]);
 async function commit(action:'hold'|'pay'|'cancel'){
    if(lock.current||uncertain)return;
    lock.current=true;epoch.current++;setBusy(true);note('서버에 확인하고 있어요.');
    const id=current?.id??crypto.randomUUID();
    let wrote=false;
    try{
        if(action==='hold'){
            const {rank:n}=await api<{rank:number}>('enter',{show});
            setRank(n);
            if(n){note('입장 순서를 기다리고 있어요.');return;}
        }
        attempt.current=id;wrote=true;
        const t=await api<Ticket>(action,action==='hold'?{id,show,seats:picked}:action==='pay'?{id,decline:fail}:{id});
        setHistory(list=>[t,...list.filter(x=>x.id!==t.id)].slice(0,10));
        setPicked([]);setFail(false);
        note(({PAID:'예매가 끝났어요. 실제로 결제된 금액은 없습니다.',HELD:'5분 안에 모의 결제를 완료하세요.',DECLINED:'승인이 거절되어 좌석을 다시 열었어요.',CANCELLED:'취소되어 좌석을 다시 열었어요.'} as Record<string,string>)[t.state]??names[t.state]);
    }catch(e){
        const code=e instanceof Problem?e.status:0;
        if(code===409){setPicked([]);note('좌석이나 예약 상태가 바뀌었어요. 다시 확인하세요.')}
        else if(code===429)note('접속이 많아요. 잠시 후 다시 시도하세요.');
        else if(wrote){setUncertain(true);note('처리 결과를 확인하고 있어요. 내역을 먼저 조회하세요.')}
        else note('접속에 실패했어요. 다시 조회하세요.');
    }finally{
        lock.current=false;setBusy(false);
        await refresh();
    }
 }
 function choose(label:string){
    if(frozen)return;
    if(picked.includes(label)){setPicked(picked.filter(s=>s!==label));note('');return}
    if(picked.length>=4){note('한 번에 네 자리까지 고를 수 있어요.');return}
    setPicked([...picked,label].sort());note('');
 }
 async function reload(){
    try{setShows(await api<Show[]>('shows?search='+encodeURIComponent(search.trim())))}catch{note('공연 목록을 확인하지 못했어요.')}
    await refresh();
    if(uncertain&&!lock.current){
        try{
            const list=await api<Ticket[]>('mine');setHistory(list);
            if(list.some(x=>x.id===attempt.current)){setUncertain(false);note('서버에 저장된 상태를 불러왔어요.')}
            else note('접수 기록이 아직 없어요. 잠시 후 다시 확인해 주세요.');
        }catch{note('처리 결과를 확인하지 못했어요.')}
    }
 }
 return <>
 <header><a className="logo" href="https://ryucho7.github.io/"><svg viewBox="0 0 36 30" width="34" aria-hidden="true"><path fill="#0c6651" d="M1 4Q1 1 5 1H31Q35 1 35 5V11A4 4 0 0 0 35 19V25Q35 29 31 29H5Q1 29 1 25V19A4 4 0 0 0 1 11Z"/><path stroke="white" strokeWidth="2" strokeDasharray="4 3" d="M23 4V28"/></svg>TicketFlow</a>
 <a href="#history">내 예매 {history.length||''}</a><a className="portfolio" href="https://ryucho7.github.io/">포트폴리오</a></header>
 <main>
 <div className="top"><h1>오늘의 공연</h1><input aria-label="공연명 또는 장르로 검색" type="search" disabled={!!current||busy} maxLength={36} value={search} placeholder="공연명 또는 장르 검색" onChange={e=>setSearch(e.target.value)}/></div>
 <div className="posters">{shows.map(c=><button className="poster" key={c.id} aria-pressed={show===c.id}
 disabled={busy||!!current||!!rank||uncertain} onClick={()=>{if(show!==c.id)switchShow(c.id);setSearch('')}}>
 <Art kind={c.id}/><span><b>{c.title}</b><small>{c.genre} · {won(c.price-10000)}부터</small></span></button>)}
 {!shows.length&&<p>{search?'검색 결과가 없어요.':'공연 목록 확인 중'}</p>}</div>
 <div className="workspace"><section className="map">
 <div className="top"><h2>좌석 선택</h2><span>{fresh?places.filter(p=>p.state==='FREE').length+'석 남음':'확인 중'}</span></div>
 <div className="stage">STAGE</div>
 <div className="grid" aria-label="A열부터 F열까지 각 8석">{['A','B','C','D','E','F'].map(row=>
  <div className="row" key={row}><b>{row}</b>{places.filter(s=>s.label.startsWith(row)).map(s=>{
    const my=labels.includes(s.label);
    return <button key={s.label} aria-label={s.label+' '+won(s.price)+' '+(my?'선택':s.state==='FREE'?'가능':s.state==='PAID'?'예매 완료':'선점 중')}
      disabled={frozen||s.state!=='FREE'} aria-pressed={my}
      className={my?'mine':s.state} onClick={()=>choose(s.label)}>{s.label.slice(1)}</button>
  })}</div>)}</div>
 <div className="legend">{['선택 가능','내 선택','선점 중','예매 완료'].map((x,i)=><span key={x}><i className={['FREE','mine','HELD','PAID'][i]}/>{x}</span>)}</div>
 <div className="foot"><span>{updated?'한국시간 '+updated:'서버 조회 중'} · {local?'실시간 알림':'8초마다 갱신'}</span><button disabled={busy} onClick={reload}>다시 조회</button></div>
 </section>
 <aside><div className="stub"><span>{current?names[current.state]:rank?'대기 '+rank+'번째':'예매표'}</span><span>{current?'#'+current.id.slice(0,8).toUpperCase():'모의 예매'}</span></div>
 <div className="paper"><h2>{concert?.title??({dawn:'새벽의 정원',wave:'파도의 온도',moon:'달빛 산책'} as Record<string,string>)[show]}</h2>
 <p>{concert?.genre??'가상 공연'} · 자유롭게 체험해 보세요</p>
 <div className="chosen">{labels.length?labels.map(l=><strong key={l}>{l}</strong>):'좌석을 1~4개 골라 주세요.'}</div>
 {current?<p className="time">{current.state==='PAID'?'체험 종료까지':'선점 만료까지'} <b>{two(Math.floor(rest/60))}분 {two(rest%60)}초</b></p>:
 <p>{places.length?'A~C열 '+won(places[0].price)+' · D~F열 '+won(places.at(-1)!.price):'가격 확인 중'}</p>}
 <div className="sum" aria-live="polite"><span>총 {labels.length}석</span><b>{won(total)}</b></div>
 {current?.state==='HELD'&&<label><input type="checkbox" checked={fail} disabled={busy} onChange={e=>setFail(e.target.checked)}/>승인 거절 상황 연습</label>}
 {!current?<button className="go" disabled={frozen||!picked.length} onClick={()=>commit('hold')}>{rank?'대기 중':'5분간 좌석 선점'}</button>:
 <>{current.state==='HELD'&&<button className="go" disabled={busy||!rest||uncertain||!fresh} onClick={()=>commit('pay')}>모의 결제하기</button>}
 {/* 완료 영수증만 같은 탭에서 조회한다. 예매와 별개인 가상 장부다. */}
 {current.state==='PAID'&&!local&&<p><a href={'/june-pay/?ticket='+encodeURIComponent(current.id)}>June Pay에서 가상 결제 연습 →</a></p>}
 <button className="back" disabled={busy||uncertain||current.state==='PAYING'||!fresh} onClick={()=>commit('cancel')}>{current.state==='PAID'?'예매 취소':'선점 해제'}</button></>}
 <div className="notice" role="status">{notice||'실제 결제 없이 연습합니다. 예매 완료 후 15분이 지나면 좌석이 다시 열립니다.'}</div>
 </div></aside></div>
 <section id="history"><h2>내 예매 내역</h2>
 {!history.length?<p>이 탭에서 선점한 좌석과 처리 결과가 여기에 표시돼요.</p>:history.map(t=><div className="line" key={t.id}><b>{names[t.state]}</b><span>{({dawn:'새벽의 정원',wave:'파도의 온도',moon:'달빛 산책'} as Record<string,string>)[t.concert]} · {t.seats.join(', ')}</span><span>{won(t.amount)}</span><small>#{t.id.slice(0,8).toUpperCase()}</small></div>)}
 </section></main>
 <footer><span>가상 공연 예매 실습 · Ryucho7</span>
   <a href="https://ryucho7.github.io/ticketflow/guide.html">18단계 실습 가이드</a>
   <a href="https://github.com/Ryucho7/ticketflow">구현 소스</a>
 </footer>
 </>
}
// 첫 좌석 조회 전 실제 앱의 읽기 응답을 확인한다.
function mount(){createRoot(document.getElementById('root')!).render(<App/>)}
if(availability)void availability.connected.then(mount);
else mount();
