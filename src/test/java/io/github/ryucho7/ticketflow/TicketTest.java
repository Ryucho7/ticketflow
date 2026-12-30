package io.github.ryucho7.ticketflow;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.*;

/** 매번 별도 PostgreSQL·Redis를 띄워 충돌·재시도·만료와 승인 직후 중단을 검증한다. */
@SpringBootTest(properties={"ticket.slots=1"})
@org.springframework.test.annotation.DirtiesContext
@AutoConfigureMockMvc
@Testcontainers
class TicketTest {
    @Container static final PostgreSQLContainer<?> pg=new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> redis=new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @DynamicPropertySource static void props(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",pg::getJdbcUrl);
        r.add("spring.datasource.username",pg::getUsername);
        r.add("spring.datasource.password",pg::getPassword);
        r.add("ticket.redis",()->"redis://"+redis.getHost()+":"+redis.getMappedPort(6379));
    }
    @Autowired Reservations app;
    @Autowired Payment payment;
    @Autowired Gate gate;
    @Autowired Dispatch dispatch;
    @Autowired MockMvc http;
    @Autowired SeatMap seatMap;
    @Autowired AuditBatch audit;

    /** 동일한 묶음을 두 번 소비해도 최초 상태와 잘못된 위치가 각각 한 번만 남는다. */
    @Test void replayBatch(){
        var rows=List.of(
            new org.apache.kafka.clients.consumer.ConsumerRecord<>("ticket-state",0,11L,"1","990011,HELD"),
            new org.apache.kafka.clients.consumer.ConsumerRecord<>("ticket-state",0,12L,"2","990012,PAID"),
            new org.apache.kafka.clients.consumer.ConsumerRecord<>("ticket-state",0,13L,"3","malformed"),
            new org.apache.kafka.clients.consumer.ConsumerRecord<>("ticket-state",0,14L,"4","990011,EXPIRED"));
        audit.consume(rows);
        audit.consume(rows);
        assertEquals(List.of("HELD","PAID"),app.db().queryForList(
            "select state from processed where seq in (990011,990012) order by seq",String.class));
        assertEquals(1,app.db().queryForObject(
            "select count(*) from audit_rejected where partition_id=0 and offset_id=13",Integer.class));
    }
    Concert show=Concert.of("dawn");

    @Autowired AvailabilityApi summary;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    /** 다른 방문자와 공유해도 되는 세 공연의 숫자만 저장한다. 적중 시에도 인증은 생략하지 않는다. */
    @Test void availabilityContract() throws Exception {
        String path="/api/availability";
        var result=http.perform(get(path).header("X-Visit","a".repeat(64)))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.shows.length()").value(3))
            .andExpect(jsonPath("$.shows[0].show").value("dawn"))
            .andExpect(jsonPath("$.shows[0].total").value(48))
            .andReturn().getResponse().getContentAsString();
        var tree=json.readTree(result);
        assertEquals(2,tree.size());
        for (var row:tree.path("shows")) assertEquals(3,row.size());
        http.perform(get(path)).andExpect(status().isForbidden());
        http.perform(get(path).header("X-Visit","a".repeat(64),"a".repeat(64))).andExpect(status().isForbidden());
    }

    /** 각 인스턴스의 로컬 캐시는 비어 있어도 Redis의 같은 집계를 공유한다. */
    @Test void redisAcrossInstancesAndCorruption() throws Exception {
        var bucket=gate.redis.<String>getBucket(AvailabilityCache.KEY,org.redisson.client.codec.StringCodec.INSTANCE);
        bucket.delete();
        var registry=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var first=new AvailabilityCache(gate,json,registry,true);
        var second=new AvailabilityCache(gate,json,registry,true);
        var data=first.read(summary::load);
        assertTrue(bucket.remainTimeToLive()>0 && bucket.remainTimeToLive()<=3000);
        assertEquals(data,second.read(()->fail("Redis 적중 시 DB 호출 금지")));
        bucket.set("{broken");
        var third=new AvailabilityCache(gate,json,registry,true);
        assertEquals(third.read(summary::load),json.readValue(bucket.get(),AvailabilityApi.Snapshot.class));
        assertEquals(1,registry.get("ticket.summary.cache").tag("result","invalid").counter().count());
        bucket.delete();
    }

    /** 첫 요청이 몰려도 한 JVM에서 최초 집계는 한 번으로 합친다. */
    @Test void singleLoadOnColdStart() throws Exception {
        var bucket=gate.redis.getBucket(AvailabilityCache.KEY);
        bucket.delete();
        var cache=new AvailabilityCache(gate,json,new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),true);
        var hits=new AtomicInteger();
        var data=summary.load();
        var start=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(16)){
            var work=new ArrayList<Future<AvailabilityApi.Snapshot>>();
            for(int i=0;i<16;i++)work.add(pool.submit(()->{
                start.await();
                return cache.read(()->{ hits.incrementAndGet(); return data; });
            }));
            start.countDown();
            for(var request:work)assertEquals(data,request.get(5,TimeUnit.SECONDS));
        }
        assertEquals(1,hits.get());
        bucket.delete();
    }

    /** Redis 키가 남아 있어도 집계 시각이 오래됐다면 DB에서 다시 읽는다. */
    @Test void staleSummaryCannotHideLiveHold() throws Exception {
        var bucket=gate.redis.<String>getBucket(AvailabilityCache.KEY,org.redisson.client.codec.StringCodec.INSTANCE);
        var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var before=summary.load();
        var id=UUID.randomUUID();
        app.hold("summary-visitor",id,show,List.of("E8"));
        try {
            var old=new AvailabilityApi.Snapshot(System.currentTimeMillis()-3001,before.shows());
            bucket.set(json.writeValueAsString(old),java.time.Duration.ofSeconds(30));
            var current=new AvailabilityCache(gate,json,metrics,true).read(summary::load);
            assertEquals(before.shows().getFirst().free()-1,current.shows().getFirst().free());
            assertEquals(1,metrics.get("ticket.summary.cache").tag("result","expired").counter().count());
            assertEquals("HELD",seatMap.view(show).get(39).state());
        } finally {
            app.cancel("summary-visitor",id);
            bucket.delete();
        }
        assertEquals("FREE",seatMap.view(show).get(39).state());
    }

    /** 경계 시각과 잘못된 집계를 거르고 DB 실패를 0석으로 바꾸지 않는다. */
    @Test void rejectOldOrUnsafeData(){
        var good=summary.load();
        long time=good.sampledAtMs();
        assertTrue(AvailabilityCache.valid(good,time+2999));
        assertFalse(AvailabilityCache.valid(good,time+3000));
        assertFalse(AvailabilityCache.valid(good,time-1));
        var rows=new ArrayList<>(good.shows());
        rows.set(0,new AvailabilityApi.Count("dawn",49,48));
        assertFalse(AvailabilityCache.valid(new AvailabilityApi.Snapshot(time,rows),time));
        var cache=new AvailabilityCache(gate,json,new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),false);
        assertThrows(IllegalStateException.class,()->cache.read(()->{throw new IllegalStateException("test");}));
    }

    /** 기존 HTTP 계약과 공연별 경계 가격을 48석 전체에 걸쳐 검사한다. */
    @Test void seatReadContract() throws Exception {
        http.perform(get("/api/seats?show=dawn")).andExpect(status().isForbidden());
        http.perform(get("/api/seats?show=dawn").header("X-Visit","a".repeat(64),"b".repeat(64)))
            .andExpect(status().isForbidden());
        http.perform(get("/api/seats?show=other").header("X-Visit","a".repeat(64)))
            .andExpect(status().isBadRequest());
        http.perform(get("/api/seats").header("X-Visit","a".repeat(64)))
            .andExpect(status().isBadRequest());
        for (Concert concert : Concert.ALL) {
            var rows=seatMap.view(concert);
            assertEquals(48,rows.size());
            for (int i=0;i<48;i++) {
                assertEquals(""+(char)('A'+i/8)+(i%8+1),rows.get(i).label());
                assertEquals(concert.price()-(i<24?0:10000),rows.get(i).price());
            }
        }
    }

    /** 같은 좌석의 선점·승인 처리·결제·취소가 다른 방문자에게도 지연 없이 보인다. */
    @Test void seatReadAfterCommit() throws Exception {
        var id=UUID.randomUUID();
        var route="/api/seats?show=moon";
        var visitor="e".repeat(64);
        app.hold("read-after-write",id,Concert.of("moon"),List.of("C8","D1"));
        http.perform(get(route).header("X-Visit",visitor))
            .andExpect(jsonPath("$[23].label").value("C8"))
            .andExpect(jsonPath("$[23].state").value("HELD"))
            .andExpect(jsonPath("$[24].price").value(35000))
            .andExpect(jsonPath("$[23].booking").doesNotExist());
        app.begin("read-after-write",id);
        payment.record("read-after-write",id,false);
        assertEquals("HELD",seatMap.view(Concert.of("moon")).get(23).state());
        app.finish(id);
        http.perform(get(route).header("X-Visit",visitor)).andExpect(jsonPath("$[24].state").value("PAID"));
        app.cancel("read-after-write",id);
        http.perform(get(route).header("X-Visit",visitor)).andExpect(jsonPath("$[24].state").value("FREE"));
    }

    /** 만료 정리 배치보다 조회가 빨라도 DB 시각 기준으로 좌석을 비운다. */
    @Test void expiredSeatBeforeCleanup() {
        var id=UUID.randomUUID();
        app.hold("expired-read",id,Concert.of("wave"),List.of("B8"));
        app.db().update("update seat set expires=statement_timestamp() where booking=?",id);
        assertEquals("FREE",seatMap.view(Concert.of("wave")).get(15).state());
        app.cancel("expired-read",id);
    }

    @Test void optimisticRejectsStaleCopy(){
        // 동일 버전을 두 번 읽고 첫 커밋 후 오래된 객체를 저장한다.
        Seat first=app.seats().findById("wave-F1").orElseThrow();
        Seat stale=app.seats().findById(first.id).orElseThrow();
        first.assign(UUID.randomUUID(),app.now().plusSeconds(5));
        app.seats().saveAndFlush(first);
        stale.assign(UUID.randomUUID(),app.now().plusSeconds(5));
        assertThrows(OptimisticLockingFailureException.class,()->app.seats().saveAndFlush(stale));
    }
    @Test void race() throws Exception {
        // 잘못된 선착순 코드에서 읽기와 쓰기 사이를 동기화해 중복 승인을 재현한다.
        var barrier=new CyclicBarrier(12);
        var unsafe=new AtomicInteger();
        var won=new AtomicInteger();
        try(var pool=Executors.newFixedThreadPool(12)){
            var jobs=new ArrayList<Future<?>>();
            for(int i=0;i<12;i++)jobs.add(pool.submit(()->{
                boolean free=unsafe.get()==0;
                barrier.await(10,TimeUnit.SECONDS);
                if(free)unsafe.incrementAndGet();
                try{
                    app.hold(UUID.randomUUID().toString(),UUID.randomUUID(),show,List.of("A1","B1"));
                    won.incrementAndGet();
                }catch(ResponseStatusException e){assertEquals(409,e.getStatusCode().value());}
                return null;
            }));
            for(var f:jobs)f.get(20,TimeUnit.SECONDS);
        }
        System.out.println("RACE unsafe="+unsafe+" locked="+won);
        assertEquals(12,unsafe.get());
        assertEquals(1,won.get());
        assertThrows(ResponseStatusException.class,()->app.hold("other",UUID.randomUUID(),show,List.of("A1","C1")));
        assertNull(app.seats().findById("dawn-C1").orElseThrow().booking);
    }
    @Test void recovery(){
        var id=UUID.randomUUID();
        var a=app.hold("paid",id,show,List.of("A2","D2"));
        assertEquals(110000,a.amount());
        assertEquals(a.id(),app.hold("paid",id,show,a.seats()).id());
        assertThrows(ResponseStatusException.class,()->app.cancel("foreign",id));
        app.begin("paid",id);
        payment.record("paid",id,false);
        // 승인 후 응답 직전에 앱이 종료된 상황이다. 원장을 보고 복구해도 승인 건수는 하나다.
        dispatch.reconcile();
        assertEquals("PAID",app.finish(id).state());
        payment.record("paid",id,false);
        assertEquals(1,app.db().queryForObject("select count(*) from mock_payment where id=?",Integer.class,id));
        assertEquals("CANCELLED",app.cancel("paid",id).state());
        assertEquals("VOID",app.db().queryForObject("select result from mock_payment where id=?",String.class,id));
    }
    @Test void staleExpiryCannotReleaseNewSeat(){
        var id=UUID.randomUUID();
        app.hold("first",id,show,List.of("D3"));
        app.db().update("update booking set expires=now()-interval '1 second' where id=?",id);
        app.db().update("update seat set expires=now()-interval '1 second' where booking=?",id);
        var next=UUID.randomUUID();
        app.hold("second",next,show,List.of("D3"));
        app.expire(id);
        assertEquals(next,app.seats().findById("dawn-D3").orElseThrow().booking);
        app.begin("second",next);
        payment.record("second",next,true);
        assertEquals("DECLINED",app.finish(next).state());
        assertNull(app.seats().findById("dawn-D3").orElseThrow().booking);
    }
    /** 모의 승인 직후 선점이 끝나면 새 좌석으로 전이하지 않고 이전 승인만 취소한다. */
    @Test void approvalPastDeadlineIsVoided(){
        var id=UUID.randomUUID();
        app.hold("late",id,show,List.of("F6"));
        app.begin("late",id);
        payment.record("late",id,false);
        app.db().update("update booking set expires=now()-interval '1 second' where id=?",id);
        app.finish(id);
        assertEquals("VOID",app.db().queryForObject("select result from mock_payment where id=?",String.class,id));
        assertEquals("EXPIRED",app.bookings().recent("late").getFirst().state);
        assertNull(app.seats().findById("dawn-F6").orElseThrow().booking);
    }
    @Test void queueAndTtl(){
        assertEquals(0,gate.enter("one","moon"));
        assertEquals(1,gate.enter("two","moon"));
        assertEquals(1,gate.enter("two","moon"));
        assertEquals(2,gate.enter("three","moon"));
        var id=UUID.randomUUID();
        gate.hold(app,"one",id,Concert.of("moon"),List.of("D4"));
        long ttl=gate.redis.getBucket("tf:hold:"+id).remainTimeToLive();
        assertTrue(ttl>0 && ttl<=300000);
        assertThrows(ResponseStatusException.class,()->gate.hold(app,"two",UUID.randomUUID(),Concert.of("moon"),List.of("D5")));
        gate.redis.getKeys().delete("tf:{moon}:pass");
        assertEquals(0,gate.enter("two","moon"));
    }
    @Test void contract() throws Exception {
        http.perform(get("/api/mine")).andExpect(status().isForbidden());
        http.perform(get("/api/seats?show=dawn").header("X-Visit","a".repeat(64)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(48)).andExpect(jsonPath("$[0].owner").doesNotExist());
        http.perform(post("/api/hold").header("X-Visit","a".repeat(64)).contentType("application/json")
            .content("{\"seats\":[\"A2\",\"A2\"]}")).andExpect(status().isBadRequest());
        dispatch.receive("90001,PAID");
        dispatch.receive("90001,PAID");
        assertEquals(1,app.db().queryForObject("select count(*) from processed where seq=90001",Integer.class));
    }
}
