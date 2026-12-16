-- Durable outgoing work (Outbox.kt): notification decisions, pushes, mail and webhook deliveries. Written in the
-- transaction that causes it, claimed with FOR UPDATE SKIP LOCKED, deleted when done.
create table outbox (
  id bigint generated always as identity primary key,
  kind smallint not null,
  target bigint not null,          -- conversation, device or bot, by kind
  payload bytea not null,
  attempts int not null default 0,
  due_at bigint not null,
  locked_until bigint not null default 0,
  last_error varchar(300),
  created_at bigint not null
);
create index outbox_due_idx on outbox (due_at);
