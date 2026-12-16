-- A server admin can suspend an app: its bots stop authenticating and nobody can install it.
alter table apps add column suspended_at bigint;
create unique index installations_bot_idx on installations (bot_user_id);
