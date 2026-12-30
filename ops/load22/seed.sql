-- 실습 전용 빈 DB에서만 한 번 실행한다. 좌석 48개 중 A1은 선점, F8은 결제 상태다.
BEGIN;
INSERT INTO booking (id, owner, concert, labels, amount, state, expires)
VALUES ('00000000-0000-4000-8000-000000000001',repeat('a',64),'dawn','A1',60000,'HELD',now()+interval '4 hours'),
       ('00000000-0000-4000-8000-000000000002',repeat('b',64),'dawn','F8',50000,'PAID',now()+interval '4 hours');
UPDATE seat s SET booking=b.id, expires=b.expires
FROM booking b WHERE b.concert=s.concert AND b.labels=s.label AND s.concert='dawn';
ANALYZE seat;
ANALYZE booking;
COMMIT;
