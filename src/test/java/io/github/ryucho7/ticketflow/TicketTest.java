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
    Concert show=Concert.of("dawn");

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
