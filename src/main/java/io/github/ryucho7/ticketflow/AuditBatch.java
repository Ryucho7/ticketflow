package io.github.ryucho7.ticketflow;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;

/** 기존 ticket-state 메시지를 묶어 기록한다. 이 소비자는 결제와 선점을 호출할 권한이 없다. */
@Service
public class AuditBatch {
    static final Pattern FORMAT = Pattern.compile("[0-9]{1,18},(HELD|PAYING|PAID|CANCELLED|DECLINED|EXPIRED)");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;

    AuditBatch(JdbcTemplate db, TransactionTemplate tx, MeterRegistry metrics) {
        this.db = db;
        this.tx = tx;
        this.metrics = metrics;
    }

    /** DB 저장 실패는 건너뛰지 않는다. 형식 오류는 아래 별도 테이블에서 관리한다. */
    @Bean
    static DefaultErrorHandler auditRetry() {
        return new DefaultErrorHandler(new FixedBackOff(2000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    /** DB 커밋 이후에만 리스너가 반환된다. 오프셋 커밋 직전 재시작돼도 기본키로 중복을 막는다. */
    @KafkaListener(topics="ticket-state", groupId="ticket-audit", autoStartup="${ticket.kafka}",
                   batch="true", properties={"max.poll.records=500","enable.auto.commit=false"})
    public void consume(List<ConsumerRecord<String,String>> records) {
        var rows = tx.execute(status -> persist(records));
        // 커밋된 신규 행만 상태별 지표에 더한다.
        for (String state : Objects.requireNonNull(rows)) {
            metrics.counter("ticket.transitions","state",state).increment();
        }
        metrics.counter("ticket.audit.received").increment(records.size());
        metrics.counter("ticket.audit.batches").increment();
    }

    private List<String> persist(List<ConsumerRecord<String,String>> records) {
        var ids = new ArrayList<Long>();
        var states = new ArrayList<String>();
        var bad = new ArrayList<Object[]>();
        for (var record : records) {
            String text = record.value();
            if (text == null || text.length() > 28 || !FORMAT.matcher(text).matches()) {
                // 원문과 키는 보관하지 않는다. 재조회 위치만 남긴다.
                bad.add(new Object[]{record.partition(),record.offset()});
                continue;
            }
            int comma = text.indexOf(',');
            ids.add(Long.parseLong(text.substring(0,comma)));
            states.add(text.substring(comma+1));
        }
        if (!bad.isEmpty()) db.batchUpdate("""
            insert into audit_rejected(partition_id,offset_id) values (?,?) on conflict do nothing
            """, bad);
        if (ids.isEmpty()) return List.of();
        // 쿼리를 문자열로 조립하지 않고 같은 길이의 두 배열을 DB에 넘긴다.
        return db.query("""
            insert into processed(seq,state)
            select * from unnest(?::bigint[],?::text[])
            on conflict (seq) do nothing returning state
            """, ps -> {
                var c = ps.getConnection();
                ps.setArray(1,c.createArrayOf("bigint",ids.toArray()));
                ps.setArray(2,c.createArrayOf("text",states.toArray()));
            }, (rs,n) -> rs.getString(1));
    }
}
