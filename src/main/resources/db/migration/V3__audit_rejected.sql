-- 잘못된 메시지는 토픽 ticket-state 안의 위치로 구분하고 원문은 저장하지 않는다.
CREATE TABLE audit_rejected (
    partition_id integer NOT NULL,
    offset_id bigint NOT NULL,
    created timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (partition_id, offset_id)
);
