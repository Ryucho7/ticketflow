-- 공연별 48석을 만든다. 좌석 한 행은 한 번에 하나의 예약만 가리킬 수 있다.
create table seat(
    id varchar(20) primary key,
    concert varchar(12) not null,
    label varchar(4) not null,
    booking uuid,
    expires timestamptz,
    version bigint not null default 0,
    unique(concert,label),
    check ((booking is null)=(expires is null))
);
insert into seat(id,concert,label)
select show_id||'-'||chr(65+r)||n,show_id,chr(65+r)||n
from unnest(array['dawn','wave','moon']) show_id,generate_series(0,5) r,generate_series(1,8) n;
-- 실제 결제수단이나 개인 정보는 받지 않는다. 모의 결제는 예약 번호당 한 번만 남긴다.
create table booking(
    id uuid primary key, owner varchar(64) not null, concert varchar(12) not null,
    labels varchar(32) not null, amount integer not null check(amount>0),
    state varchar(16) not null check(state in ('HELD','PAYING','PAID','CANCELLED','EXPIRED','DECLINED')),
    expires timestamptz not null, version bigint not null default 0
);
create index booking_due on booking(state,expires);
create index booking_owner on booking(owner);
create table mock_payment(
    id uuid primary key references booking on delete cascade,
    result text not null check(result in ('APPROVED','DECLINED','VOID'))
);
-- 같은 상태 전환의 이벤트를 두 번 기록하지 않는다. 외부 전송에는 방문 키가 없다.
create table outbox(
    seq bigserial primary key, booking uuid not null, concert text not null, state text not null,
    sent boolean not null default false, created timestamptz not null default now(),
    unique(booking,state)
);
create index unsent on outbox(seq) where not sent;
create table processed(seq bigint primary key, state text not null, created timestamptz not null default now());
