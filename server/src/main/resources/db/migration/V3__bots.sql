-- Bots have no email.
alter table users alter column email drop not null;

create table bots (
  user_id bigint primary key references users (id),
  workspace_id bigint not null references workspaces (id),
  created_by bigint not null references users (id),
  webhook_url text,
  webhook_secret varchar(64),
  created_at bigint not null
);
