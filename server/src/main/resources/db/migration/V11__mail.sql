-- Single-use tokens sent by mail (kind 1: verify email, 2: reset password). Only hashes are stored.
create table email_tokens (
  token_hash varchar(64) primary key,
  user_id bigint not null references users (id),
  kind smallint not null,
  expires_at bigint not null,
  created_at bigint not null
);

-- Email digest (F1): when the last digest window ended, and when events happened.
alter table notification_settings add column last_digest_at bigint not null default 0;
alter table events add column created_at bigint;
