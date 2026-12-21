-- "Send feedback" from clients: kept here, relayed to ORBITS_FEEDBACK_URL by the outbox (Feedback.kt).
create table feedback (
    id bigint generated always as identity primary key,
    user_id bigint not null references users(id) on delete cascade,
    workspace_id bigint references workspaces(id) on delete set null,
    text text not null,
    client varchar(40) not null default '',
    client_version varchar(40) not null default '',
    created_at bigint not null,
    relayed_at bigint
);
create index feedback_created_idx on feedback (created_at);
