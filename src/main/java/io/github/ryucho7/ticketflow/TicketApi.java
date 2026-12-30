package io.github.ryucho7.ticketflow;

import jakarta.servlet.http.HttpServletRequest;
import java.security.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.dao.*;
import org.redisson.client.RedisException;
import static org.springframework.http.HttpStatus.*;

/** 가격과 소유권은 서버가 결정한다. 사용자는 무작위 방문 키 외의 개인정보를 보내지 않는다. */
@RestController
@RequestMapping("/api")
public class TicketApi {
    private final Reservations app;
    private final Gate gate;
    private final Payment payment;
    private final Search search;
    public TicketApi(Reservations app,Gate gate,Payment payment,Search search){
        this.app=app;this.gate=gate;this.payment=payment;this.search=search;
    }
    static String owner(HttpServletRequest r){
        var keys=r.getHeaders("X-Visit");
        var key=keys.hasMoreElements()?keys.nextElement():"";
        if(keys.hasMoreElements()||!key.matches("[a-f0-9]{64}"))throw new ResponseStatusException(FORBIDDEN);
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public record Entry(String show){}
    public record Selection(String show,UUID id,List<String> seats){}
    public record Purchase(UUID id,Boolean decline){}
    public record Cancel(UUID id){}
    public record Place(String label,String state,int price){}
    private static UUID checked(UUID id){
        if(id==null||id.version()!=4||id.variant()!=2)throw new ResponseStatusException(BAD_REQUEST);
        return id;
    }
    @GetMapping("/shows")
    public List<Concert> shows(@RequestParam(defaultValue="")String search,HttpServletRequest request){
        owner(request);
        if(search.length()>36)throw new ResponseStatusException(BAD_REQUEST);
        return this.search.find(search.trim());
    }
    /** 다른 방문자의 예약 번호는 공개하지 않는다. */
    @GetMapping("/seats")
    public List<Place> map(@RequestParam String show,HttpServletRequest request){
        owner(request);
        Concert concert=Concert.of(show);
        var seats=app.seats().findByConcertOrderByLabel(show);
        Instant now=app.now();
        Set<UUID> paid=new HashSet<>();
        app.bookings().findAllById(seats.stream().filter(s->s.busy(now)).map(s->s.booking).toList())
                .forEach(b->{if(b.state.equals("PAID"))paid.add(b.id);});
        return seats.stream().map(s->new Place(s.label,!s.busy(now)?"FREE":paid.contains(s.booking)?"PAID":"HELD",
                concert.quote(List.of(s.label)))).toList();
    }
    @GetMapping("/mine")
    public List<Booking.Ticket> mine(HttpServletRequest request) {
        return app.bookings().findTop10ByOwnerOrderByExpiresDesc(owner(request)).stream().map(Booking::ticket).toList();
    }
    @PostMapping("/enter")
    public Map<String,Long> enter(@RequestBody Entry in,HttpServletRequest r){
        return Map.of("rank",gate.enter(owner(r),Concert.of(in.show()).id()));
    }
    @PostMapping("/hold")
    public Booking.Ticket hold(@RequestBody Selection in,HttpServletRequest r){
        var seats=in.seats();
        if(seats==null||seats.isEmpty()||seats.size()>4||new HashSet<>(seats).size()!=seats.size()||
                !seats.stream().allMatch(s->s!=null&&s.matches("[A-F][1-8]")))throw new ResponseStatusException(BAD_REQUEST);
        return gate.hold(app,owner(r),checked(in.id()),Concert.of(in.show()),seats.stream().sorted().toList());
    }
    /** 선점과 결제 사이에 중단되면 다음 조회와 복구 작업으로 기존 번호를 대조한다. */
    @PostMapping("/pay")
    public Booking.Ticket pay(@RequestBody Purchase in,HttpServletRequest r){
        String user=owner(r);
        UUID id=checked(in.id());
        if(in.decline()==null)throw new ResponseStatusException(BAD_REQUEST);
        app.begin(user,id);
        payment.record(user,id,in.decline());
        return app.finish(id);
    }
    @PostMapping("/cancel")
    public Booking.Ticket cancel(@RequestBody Cancel in,HttpServletRequest r){
        return app.cancel(owner(r),checked(in.id()));
    }
    @ExceptionHandler({DataIntegrityViolationException.class,ConcurrencyFailureException.class})
    @ResponseStatus(CONFLICT) void conflict(){}
    @ExceptionHandler(RedisException.class)
    @ResponseStatus(SERVICE_UNAVAILABLE) void waitForRedis(){}
}
