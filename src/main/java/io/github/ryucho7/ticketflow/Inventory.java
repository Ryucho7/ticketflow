package io.github.ryucho7.ticketflow;

import java.util.*;
import java.time.Instant;
import org.springframework.data.jpa.repository.*;
import jakarta.persistence.LockModeType;

/** 동일 공연의 좌석 잠금 순서를 고정해 여러 좌석을 함께 요청할 때 교착 가능성을 줄인다. */
interface Inventory extends JpaRepository<Seat,String> {
    /** 선점·결제·취소의 쓰기 잠금은 조회 최적화와 분리해 그대로 유지한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Seat s where s.concert=:show and s.label in :labels order by s.id")
    List<Seat> lock(String show,List<String> labels);
}

/** 예약 자체의 잠금이 먼저다. 결제·취소·만료가 같은 순서로 진입한다. */
interface Bookings extends JpaRepository<Booking,UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from Booking b where b.id=:id")
    Optional<Booking> lock(UUID id);
    /** 취소한 표가 많아도 현재 유효한 예매를 먼저 보여 준다. */
    @Query(value="""
        select * from booking where owner=:owner
        order by (expires>statement_timestamp() and state in ('HELD','PAYING','PAID')) desc, expires desc
        limit 10
        """,nativeQuery=true)
    List<Booking> recent(String owner);
    List<Booking> findByOwnerAndStateInAndExpiresAfter(String owner,List<String> states,Instant now);
}
