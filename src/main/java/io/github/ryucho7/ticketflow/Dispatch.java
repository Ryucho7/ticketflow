package io.github.ryucho7.ticketflow;

import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import io.micrometer.core.instrument.MeterRegistry;

/** 처리 중인 결제는 승인 원장을 보고 마무리한다. 결제 요청 자체를 자동 재전송하지 않는다. */
@Component
public class Dispatch {
    final Reservations app;
    final SimpMessagingTemplate bus;
    final KafkaTemplate<String,String> kafka;
    final boolean enabled;
    final MeterRegistry metrics;
    Dispatch(Reservations app,SimpMessagingTemplate bus,KafkaTemplate<String,String> kafka,
             @Value("${ticket.kafka}") boolean enabled,MeterRegistry metrics) {
        this.app=app;this.bus=bus;this.kafka=kafka;this.enabled=enabled;this.metrics=metrics;
    }
    @Scheduled(fixedDelay=2000)
    public void reconcile(){
        app.db().queryForList("""
          select id from booking where state in ('HELD','PAYING','PAID') and expires<=now()
          order by expires limit 100
          """,UUID.class).forEach(app::expire);
        app.db().queryForList("""
          select id from booking join mock_payment using(id) where state='PAYING' limit 100
          """,UUID.class).forEach(app::finish);
    }

    /** Kafka를 켠 경우 브로커 확인 후에만 발송 완료를 남긴다. 중복 전달은 소비자가 제거한다. */
    @Scheduled(fixedDelay=650)
    public void send() {
        for(var row:app.db().queryForList("select seq,concert,state from outbox where not sent order by seq limit 80")){
            var seq=row.get("seq").toString();
            String text=seq+","+row.get("state");
            try{
                if(enabled)kafka.send("ticket-state",seq,text).get(4,TimeUnit.SECONDS);
                else receive(text);
                bus.convertAndSend("/topic/seats",row.get("concert").toString());
                app.db().update("update outbox set sent=true where seq=?",Long.parseLong(seq));
            }catch(Exception later){
                if(later instanceof InterruptedException)Thread.currentThread().interrupt();
                metrics.counter("ticket.dispatch.errors").increment();
                break;
            }
        }
    }
    @KafkaListener(topics="ticket-state",groupId="ticket-audit",autoStartup="${ticket.kafka}")
    public void receive(String record){
        if(!record.matches("[0-9]{1,18},(HELD|PAYING|PAID|CANCELLED|DECLINED|EXPIRED)"))return;
        var pair=record.split(",");
        if(app.db().update("insert into processed(seq,state) values (?,?) on conflict do nothing",Long.parseLong(pair[0]),pair[1])==1)
            metrics.counter("ticket.transitions","state",pair[1]).increment();
    }
    /** 익명 체험 이력은 결제 복구 여유를 둔 뒤 정리한다. 미발송 건은 지우지 않는다. */
    @Scheduled(fixedDelay=600000)
    public void tidy(){
        app.db().update("delete from booking where state in ('CANCELLED','DECLINED','EXPIRED') and expires<now()-interval '1 hour'");
        app.db().update("delete from outbox where sent and created<now()-interval '1 day'");
        app.db().update("delete from processed where created<now()-interval '7 days'");
    }
}
