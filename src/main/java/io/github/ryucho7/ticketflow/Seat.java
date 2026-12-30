package io.github.ryucho7.ticketflow;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** 공연과 위치로 식별한 좌석. 예약이 만료되면 이전 주문이 새 주문을 해제할 수 없다. */
@Entity
public class Seat {
    @Id String id;
    String concert;
    String label;
    UUID booking;
    Instant expires;
    @Version long version;
    protected Seat() {}

    boolean busy(Instant now) { return booking!=null && expires.isAfter(now); }
    void assign(UUID id,Instant until) { booking=id; expires=until; }
    void release(UUID original) {
        if(original.equals(booking)) assign(null,null);
    }
}
