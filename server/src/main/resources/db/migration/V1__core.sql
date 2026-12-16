-- Timestamps are unix milliseconds (bigint), matching the protocol (D4).
-- Indexed text columns are varchar: the jOOQ DDL simulation (H2) cannot index text/bytea (D1).

create table users (
  id bigint generated always as identity primary key,
  handle varchar(32) not null unique,
  email varchar(254) not null unique,
  email_verified boolean not null default false,
  display_name text not null,
  password_hash text,
  is_bot boolean not null default false,
  created_at bigint not null
);

-- Server-level scopes (D10).
create table server_grants (
  user_id bigint not null references users (id),
  scope varchar(64) not null,
  primary key (user_id, scope)
);

create table devices (
  id bigint generated always as identity primary key,
  user_id bigint not null references users (id),
  name text not null,
  created_at bigint not null
);

-- One session per device. Only the hex SHA-256 of the token is stored.
create table sessions (
  token_hash varchar(64) primary key,
  user_id bigint not null references users (id),
  device_id bigint not null references devices (id),
  created_at bigint not null,
  last_used_at bigint not null
);

create index sessions_device_idx on sessions (device_id);
create index sessions_user_idx on sessions (user_id);

create table workspaces (
  id bigint generated always as identity primary key,
  name text not null,
  created_by bigint not null references users (id),
  created_at bigint not null
);

create table workspace_members (
  workspace_id bigint not null references workspaces (id),
  user_id bigint not null references users (id),
  joined_at bigint not null,
  primary key (workspace_id, user_id)
);

create index workspace_members_user_idx on workspace_members (user_id);

-- Workspace-level scopes (D10).
create table workspace_grants (
  workspace_id bigint not null,
  user_id bigint not null,
  scope varchar(64) not null,
  primary key (workspace_id, user_id, scope),
  foreign key (workspace_id, user_id) references workspace_members (workspace_id, user_id) on delete cascade
);

create table invites (
  code_hash varchar(64) primary key,
  workspace_id bigint not null references workspaces (id),
  created_by bigint not null references users (id),
  max_uses int not null, -- 0 = unlimited
  uses int not null default 0,
  expires_at bigint not null,
  created_at bigint not null
);

create table conversations (
  id bigint generated always as identity primary key,
  workspace_id bigint not null references workspaces (id),
  kind smallint not null,
  name text not null default '',
  topic text not null default '',
  e2ee boolean not null,
  last_seq bigint not null default 0,
  created_at bigint not null
);

create index conversations_workspace_idx on conversations (workspace_id);

create table members (
  conversation_id bigint not null references conversations (id),
  user_id bigint not null references users (id),
  last_read_seq bigint not null default 0,
  joined_at bigint not null,
  primary key (conversation_id, user_id)
);

create index members_user_idx on members (user_id);

-- payload is the serialized orbits.v1.Event; the other columns exist for lookup.
create table events (
  conversation_id bigint not null references conversations (id),
  seq bigint not null,
  sender_device_id bigint not null,
  client_msg_id bigint not null,
  payload bytea not null,
  primary key (conversation_id, seq)
);

create unique index events_dedup_idx on events (sender_device_id, client_msg_id);
