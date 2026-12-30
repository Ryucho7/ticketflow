package io.github.ryucho7.ticketflow;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.*;
import static org.springframework.http.HttpStatus.CONFLICT;
import org.springframework.web.server.ResponseStatusException;

/** 선점부터 취소·만료까지 주문번호 하나로 추적한다. 모의 결제 도중에는 결제 결과부터 확인한다. */
@Entity
public class Booking {
    @Id UUID id;
    String owner;
    String concert;
    String labels;
    int amount;
    String state;
    Instant expires;
    @Version Long version;
    protected Booking() {}
    Booking(UUID id,String owner,Concert concert,List<String> labels,Instant now) {
        this.id=id; this.owner=owner; this.concert=concert.id(); this.labels=String.join(",",labels);
        amount=concert.quote(labels); state="HELD"; expires=now.plusSeconds(300);
    }
    List<String> positions() {return List.of(labels.split(","));}
    boolean active() {return Set.of("HELD","PAYING","PAID").contains(state);}
    void require(boolean ok) {if(!ok)throw new ResponseStatusException(CONFLICT);}
    /** 소유자 해시는 반환하지 않는다. */
    public record Ticket(UUID id,String concert,List<String> seats,int amount,String state,Instant expires){}
    Ticket ticket(){return new Ticket(id,concert,positions(),amount,state,expires);}
}
