-- Sign-in and password attempts, for investigating misuse. Never what was typed. Deleted after 90 days (docs/operations.md).
create table login_log (
  id bigint generated always as identity primary key,
  at bigint not null,
  action varchar(16) not null,  -- login, password_change, password_reset
  result varchar(16) not null,  -- ok, rejected, suspended, limited
  user_id bigint,               -- null: no such account. No reference, so deleting an account keeps the record.
  source_ip varchar(45)
);
create index login_log_at on login_log (at);
create index login_log_user on login_log (user_id, at);
