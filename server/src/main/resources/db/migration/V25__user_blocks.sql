create table server_policy (
    singleton boolean primary key default true check (singleton),
    public_server boolean not null default false
);
insert into server_policy default values;

create table user_blocks (
    blocker_id bigint not null references users(id) on delete cascade,
    blocked_id bigint not null references users(id) on delete cascade,
    primary key (blocker_id, blocked_id),
    check (blocker_id <> blocked_id)
);
create index user_blocks_blocked_idx on user_blocks (blocked_id);
