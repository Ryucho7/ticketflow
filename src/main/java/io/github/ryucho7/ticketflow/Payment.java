package io.github.ryucho7.ticketflow;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.CONFLICT;

/** 모의 결제사 장부. 예약 변경과 별도로 커밋해 승인 직후의 중단을 재현한다. */
@Service
public class Payment {
    private final Reservations app;
    public Payment(Reservations app){this.app=app;}

    /** 동일 예약 번호에서 첫 결론만 유효하다. 다른 결론을 요청해도 변경하지 않는다. */
    @Transactional
    public void record(String owner,UUID id,boolean decline) {
        Booking b=app.own(id,owner);
        String result=decline?"DECLINED":"APPROVED";
        if(b.state.equals("PAYING")&&app.now().isBefore(b.expires))
            app.db().update("insert into mock_payment values (?,?) on conflict do nothing",id,result);
        var rows=app.db().queryForList("select result from mock_payment where id=?",String.class,id);
        if(!rows.contains(result))throw new ResponseStatusException(CONFLICT);
    }
}
