alter table users add column suspended_at bigint;
alter table users add column deleted_at bigint;

-- Outcomes of bot webhook deliveries, kept 7 days (bodies are not stored).
create table webhook_deliveries (
  id bigint generated always as identity primary key,
  bot_user_id bigint not null,
  url text not null,
  delivered boolean not null,
  http_status int not null,
  attempts int not null,
  error text not null default '',
  created_at bigint not null
);
create index webhook_deliveries_bot_idx on webhook_deliveries (bot_user_id, id);
