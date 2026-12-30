package io.github.ryucho7.ticketflow;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

/** 실제 PG 및 운영 데이터와 격리된 예매 DB, 모의 승인 DB, Redis를 따로 기동한다. */
@SpringBootTest
@org.springframework.test.annotation.DirtiesContext
@Testcontainers
class SagaTest {
    @Container static final PostgreSQLContainer<?> tickets = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final PostgreSQLContainer<?> bank = new PostgreSQLContainer<>("postgres:17-alpine");
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",tickets::getJdbcUrl);
        r.add("spring.datasource.username",tickets::getUsername);
        r.add("spring.datasource.password",tickets::getPassword);
        r.add("ticket.redis",()->"redis://"+redis.getHost()+":"+redis.getMappedPort(6379));
    }

    @Autowired Reservations app;
    @Autowired TransactionTemplate tx;
    JdbcTemplate bankDb;
    SagaCoordinator saga;
    UUID id;
    String user;
    int amount;

    /** 별도의 접속으로 결론과 보상 횟수를 영속화한다. 테스트마다 소유자와 번호를 분리한다. */
    @BeforeEach void setup() {
        bankDb = new JdbcTemplate(new DriverManagerDataSource(bank.getJdbcUrl(),bank.getUsername(),bank.getPassword()));
        bankDb.execute("""
            create table if not exists decision(id uuid primary key, amount int not null,
            result text not null check(result in ('APPROVED','DECLINED','VOID')), voids int not null default 0)
            """);
        id=UUID.randomUUID();
        user=UUID.randomUUID().toString();
        saga=new SagaCoordinator(app,bankDb,tx);
    }

    private void begin(String label) {
        amount=app.hold(user,id,Concert.of("moon"),List.of(label)).amount();
        assertThrows(ResponseStatusException.class,()->saga.start("other",id));
        assertTrue(saga.start(user,id));
        assertFalse(saga.start(user,id));
    }

    /** 응답 유실 시 결제를 반복하지 않고 기존 번호로만 조회한다. */
    @Test void unknownThenApproved() {
        begin("A1");
        assertEquals("UNKNOWN",saga.recover(id));
        assertEquals("PAYING",app.bookings().findById(id).orElseThrow().state);
        assertEquals(0,bankDb.queryForObject("select count(*) from decision where id=?",Integer.class,id));
        assertEquals(1,saga.decide(id,amount,false));
        assertEquals(0,saga.decide(id,amount,true));
        assertEquals("PAID",new SagaCoordinator(app,bankDb,tx).recover(id));
        assertEquals("PAID",saga.recover(id));
        assertEquals(1,app.db().queryForObject("select count(*) from outbox where booking=? and state='PAID'",Integer.class,id));
    }

    /** 승인 뒤 중단되어 이미 만료됐고 다른 사람이 선점했다면 외부 승인만 한 번 취소한다. */
    @Test void compensateAfterExpiry() {
        begin("B2");
        saga.decide(id,amount,false);
        app.db().update("update booking set expires=now()-interval '1 minute' where id=?",id);
        app.db().update("update seat set expires=now()-interval '1 minute' where booking=?",id);
        app.expire(id);
        UUID other=UUID.randomUUID();
        app.hold("other",other,Concert.of("moon"),List.of("B2"));
        for (int i=0;i<2;i++) assertEquals("EXPIRED",new SagaCoordinator(app,bankDb,tx).recover(id));
        assertEquals(1,bankDb.queryForObject("select voids from decision where id=? and result='VOID'",Integer.class,id));
        assertEquals(other,app.seats().findById("moon-B2").orElseThrow().booking);
    }

    /** 거절은 선점을 해제하고 취소 요청을 보내지 않는다. */
    @Test void declined() {
        begin("C3");
        saga.decide(id,amount,true);
        assertEquals("DECLINED",saga.recover(id));
        assertNull(app.seats().findById("moon-C3").orElseThrow().booking);
        assertEquals(0,bankDb.queryForObject("select voids from decision where id=?",Integer.class,id));
    }

    /** 다른 금액의 승인은 자동 확정하지 않는다. */
    @Test void mismatchedAmount() {
        begin("D4");
        saga.decide(id,amount+1,false);
        assertEquals("REVIEW",saga.recover(id));
        assertEquals("PAYING",app.bookings().findById(id).orElseThrow().state);
        assertEquals(0,app.db().queryForObject("select count(*) from mock_payment where id=?",Integer.class,id));
    }

    /** 확정된 예약을 취소한 후에도 원장 보상은 여러 번 실행되지 않는다. */
    @Test void cancelled() {
        begin("E5");
        saga.decide(id,amount,false);
        assertEquals("PAID",saga.recover(id));
        app.cancel(user,id);
        assertEquals("CANCELLED",saga.recover(id));
        assertEquals("CANCELLED",saga.recover(id));
        assertEquals(1,bankDb.queryForObject("select voids from decision where id=? and result='VOID'",Integer.class,id));
    }
}
