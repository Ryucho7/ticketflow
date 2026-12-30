package io.github.ryucho7.ticketflow;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 두 PostgreSQL 서버를 사용하는 실습 전용 오케스트레이터.
 * 예매 DB는 기존 서비스가, 별도 모의 결제 원장은 독립 연결이 커밋한다.
 * 공개 /pay와 격리하기 위해 테스트 소스에 둔다.
 */
final class SagaCoordinator {
    private final Reservations bookings;
    private final JdbcTemplate ledger;
    private final TransactionTemplate local;

    SagaCoordinator(Reservations bookings, JdbcTemplate ledger, TransactionTemplate local) {
        this.bookings = bookings;
        this.ledger = ledger;
        this.local = local;
    }

    /** 최초 요청에만 사용한다. 소유자 검증 후 PAYING을 커밋하고 승인 요청 권리를 한 번만 얻는다. */
    boolean start(String owner, UUID id) {
        return Boolean.TRUE.equals(local.execute(status -> {
            var b = bookings.own(id, owner);
            if (!b.state.equals("HELD")) return false;
            bookings.begin(owner, id);
            return true;
        }));
    }

    /** 모의 결제사 내부 동작이다. 재전송으로 최초 결론을 덮어쓸 수 없다. */
    int decide(UUID id, int amount, boolean decline) {
        return ledger.update("""
            insert into decision(id, amount, result) values (?,?,?)
            on conflict (id) do nothing
            """,id, amount, decline ? "DECLINED" : "APPROVED");
    }

    /** 중단 후에는 같은 번호의 결론을 조회한다. 결과가 없으면 승인도 실패도 추정하지 않는다. */
    String recover(UUID id) {
        var records = ledger.query("select amount,result from decision where id=?",
                (rs,n) -> new Decision(rs.getInt(1),rs.getString(2)),id);
        if (records.isEmpty()) return "UNKNOWN";
        var remote = records.getFirst();
        String state = local.execute(status -> {
            var b = bookings.bookings().lock(id).orElseThrow();
            if (remote.amount != b.amount) return "REVIEW";
            if (!b.state.equals("PAYING")) return b.state;
            if (remote.result.equals("VOID")) return "REVIEW";
            // 예매 DB의 원장에는 확인된 회신만 반영한다. 기존 좌석 소유권·시각 검사를 그대로 재사용한다.
            bookings.db().update("insert into mock_payment values (?,?) on conflict do nothing",id,remote.result);
            var saved = bookings.db().queryForObject("select result from mock_payment where id=?",String.class,id);
            if (!remote.result.equals(saved)) return "REVIEW";
            return bookings.finish(id).state();
        });
        // 보상 직전에 중단돼도 예매의 종료 상태와 외부 승인 기록이 남아 다음 대조에서 이어진다.
        if (("EXPIRED".equals(state) || "CANCELLED".equals(state)) && remote.result.equals("APPROVED")) {
            ledger.update("update decision set result='VOID', voids=voids+1 where id=? and result='APPROVED'",id);
        }
        return state;
    }

    private record Decision(int amount, String result) {}
}
