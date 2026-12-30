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
    /** 화면과 예매가 동일한 가격 규칙을 쓴다. 한 좌석의 조회에는 목록을 만들지 않는다. */
    int seatPrice(String label) {
        return price - (label.charAt(0) > 'C' ? 10000 : 0);
    }

    /** 여러 좌석을 예매할 때도 단가를 한 곳에서 계산한다. */
    int quote(List<String> labels) {
        return labels.stream().mapToInt(this::seatPrice).sum();
    }
}
