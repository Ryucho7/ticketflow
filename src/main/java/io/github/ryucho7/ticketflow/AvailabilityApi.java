package io.github.ryucho7.ticketflow;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 세 공연의 참고용 잔여석만 공개한다. 실제 좌석 선택에는 기존 /api/seats를 사용한다. */
@RestController
public class AvailabilityApi {
    private final AvailabilityCache cache;
    private final JdbcTemplate db;

    public AvailabilityApi(AvailabilityCache cache, JdbcTemplate db) {
        this.cache = cache;
        this.db = db;
    }

    public record Count(String show, int free, int total) {}
    public record Snapshot(long sampledAtMs, List<Count> shows) {}

    /** 캐시 적중 시에도 방문 키를 먼저 검사하고 브라우저의 추가 캐싱을 막는다. */
    @GetMapping("/api/availability")
    public ResponseEntity<Snapshot> availability(HttpServletRequest request) {
        TicketApi.owner(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cache.read(this::load));
    }

    /** 모든 공연을 같은 DB 시각으로 집계한다. 만료 정리 작업이 늦어도 빈자리로 센다. */
    Snapshot load() {
        long start = System.currentTimeMillis();
        List<Count> rows = db.query("""
            select concert, count(*) filter (
                where expires is null or expires <= statement_timestamp()
            ) as free_seats, count(*) as total_seats
            from seat group by concert order by concert
            """, (rs, index) -> new Count(rs.getString(1), rs.getInt(2), rs.getInt(3)));
        return new Snapshot(start, List.copyOf(rows));
    }
}
