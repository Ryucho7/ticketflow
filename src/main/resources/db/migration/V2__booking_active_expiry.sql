-- 만료 작업이 읽는 활성 상태만 시간순으로 찾는다. 상태별 조회용 기존 인덱스는 보존한다.
CREATE INDEX booking_active_expiry ON booking (expires) INCLUDE (id)
    WHERE state IN ('HELD','PAYING','PAID');
