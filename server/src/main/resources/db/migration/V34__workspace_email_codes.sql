create table workspace_email_codes (
    user_id bigint primary key references users(id) on delete cascade,
    email text not null,
    digest text not null,
    sent_at bigint not null,
    attempts integer not null default 0
);
