package io.github.ryucho7.ticketflow;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/** 좌석과 예매, 이벤트를 한 트랜잭션에서 바꾼다. Redis의 잠금이 끝나도 DB가 최종 판단한다. */
@Service
public class Reservations {
    private final Inventory seats;
    private final Bookings bookings;
    private final JdbcTemplate db;
    // 트랜잭션 프록시의 필드를 직접 읽지 않고 실제 서비스의 의존성을 참조한다.
    Inventory seats(){return seats;}
    Bookings bookings(){return bookings;}
    JdbcTemplate db(){return db;}
    public Reservations(Inventory seats,Bookings bookings,JdbcTemplate db) {
        this.seats=seats; this.bookings=bookings; this.db=db;
    }

    /** 만료는 서버 DB의 절대시각으로 판단한다. */
    Instant now() {return db.queryForObject("select clock_timestamp()",java.sql.Timestamp.class).toInstant();}
    private void event(Booking b) {
        db.update("insert into outbox(booking,concert,state) values (?,?,?) on conflict do nothing",b.id,b.concert,b.state);
    }
    Booking own(UUID id,String owner) {
        return bookings.lock(id).filter(b->b.owner.equals(owner)).orElseThrow(()->new ResponseStatusException(NOT_FOUND));
    }
    /** 한 방문에 한 건만 활성화한다. 재요청은 같은 입력일 때 원래 결과를 반환한다. */
    @Transactional
    public Booking.Ticket hold(String owner,UUID id,Concert show,List<String> labels) {
        db.execute("set local lock_timeout='2s'");
        db.query("select pg_advisory_xact_lock(hashtext(?))",rs->{},owner);
        var previous=bookings.lock(id);
        if(previous.isPresent()){
            Booking b=previous.get();
            b.require(b.owner.equals(owner)&&b.concert.equals(show.id())&&b.positions().equals(labels));
            return b.ticket();
        }
        var chosen=seats.lock(show.id(),labels);
        Instant now=now();
        if(chosen.size()!=labels.size() || chosen.stream().anyMatch(s->s.busy(now)) ||
           !bookings.findByOwnerAndStateInAndExpiresAfter(owner,List.of("HELD","PAYING","PAID"),now).isEmpty())
            throw new ResponseStatusException(CONFLICT);
        Booking b=new Booking(id,owner,show,labels,now);
        bookings.save(b);
        chosen.forEach(s->s.assign(id,b.expires));
        event(b);
        return b.ticket();
    }

    /** 모의 PG 호출 전에 처리 중 상태를 커밋한다. 오래된 요청을 다시 승인하지 않는다. */
    @Transactional
    public Booking.Ticket begin(String owner,UUID id) {
        Booking b=own(id,owner);
        if(b.state.equals("PAID")||b.state.equals("DECLINED")||b.state.equals("PAYING"))return b.ticket();
        b.require(b.state.equals("HELD") && now().isBefore(b.expires));
        b.state="PAYING";
        event(b);
        return b.ticket();
    }

    /** 승인 결과와 좌석 소유권을 대조한다. 승인 직후 만료된 경우에는 승인 취소로 보상한다. */
    @Transactional
    public Booking.Ticket finish(UUID id) {
        Booking b=bookings.lock(id).orElseThrow(()->new ResponseStatusException(NOT_FOUND));
        if(!b.state.equals("PAYING"))return b.ticket();
        var payment=db.queryForList("select result from mock_payment where id=?",String.class,id);
        var set=seats.lock(b.concert,b.positions());
        Instant now=now();
        if(now.isBefore(b.expires)&&set.stream().allMatch(s->id.equals(s.booking))){
            if(payment.isEmpty())return b.ticket();
            if(payment.getFirst().equals("APPROVED")){
                b.state="PAID";
                b.expires=now.plusSeconds(900);
                set.forEach(s->s.assign(id,b.expires));
                event(b);
                return b.ticket();
            }
            return free(b,set,"DECLINED");
        }
        return free(b,set,"EXPIRED");
    }
    private Booking.Ticket free(Booking b,List<Seat> set,String state) {
        db.update("update mock_payment set result='VOID' where id=? and result='APPROVED'",b.id);
        set.forEach(s->s.release(b.id));
        b.state=state;
        event(b);
        return b.ticket();
    }
    /** 취소는 본인만 할 수 있다. 결제 확인 중에는 먼저 대조한다. */
    @Transactional
    public Booking.Ticket cancel(String owner,UUID id) {
        Booking b=own(id,owner);
        b.require(!b.state.equals("PAYING"));
        return b.active()?free(b,seats.lock(b.concert,b.positions()),"CANCELLED"):b.ticket();
    }
    /** 정리 시각에 이미 다른 사람이 잡은 좌석은 release에서 제외한다. */
    @Transactional
    public void expire(UUID id) {
        bookings.lock(id).filter(b->b.active()&&!b.expires.isAfter(now()))
            .ifPresent(b->free(b,seats.lock(b.concert,b.positions()),"EXPIRED"));
    }
}
