package io.github.ryucho7.ticketflow;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 좌석 조회 전용 경로다. 같은 시점의 48석을 읽고 중간 Object 배열 없이 응답을 만든다. */
@Repository
public class SeatMap {
    private final JdbcTemplate db;

    public SeatMap(JdbcTemplate db) {
        this.db = db;
    }

    /** 선점 유효 시간은 이전과 같이 DB 시각으로 판정하고 방문자 정보는 읽지 않는다. */
    public List<TicketApi.Place> view(Concert concert) {
        return db.query("""
            select s.label, case when s.expires is null or s.expires<=statement_timestamp() then 'FREE'
                           when b.state='PAID' then 'PAID' else 'HELD' end
            from seat s left join booking b on s.booking=b.id
            where s.concert=? order by s.label
            """, (row, index) -> {
                String label = row.getString(1);
                return new TicketApi.Place(label, row.getString(2), concert.seatPrice(label));
            }, concert.id());
    }
}
