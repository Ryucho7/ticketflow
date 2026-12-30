package io.github.ryucho7.ticketflow;

import java.util.List;
import java.util.Map;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** 실제 공연과 무관한 세 가지 가상 공연이다. 가격은 좌석 등급에 따라 서버가 정한다. */
public record Concert(String id,String title,String genre,int price) {
    static final List<Concert> ALL=List.of(new Concert("dawn","새벽의 정원","재즈",60000),
            new Concert("wave","파도의 온도","인디 밴드",55000),new Concert("moon","달빛 산책","현악 사중주",45000));
    static Concert of(String id) {
        return ALL.stream().filter(c->c.id.equals(id)).findFirst()
                .orElseThrow(()->new ResponseStatusException(BAD_REQUEST));
    }
    /** A~C는 기본 가격, D~F는 1만 원 할인한다. */
    int quote(List<String> labels) {
        return labels.stream().mapToInt(s->price-(s.charAt(0)>'C'?10000:0)).sum();
    }
}
