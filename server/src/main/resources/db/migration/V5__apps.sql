-- OAuth apps (app.proto). Secrets and codes are stored as SHA-256 hex only.
create table apps (
  id bigint generated always as identity primary key,
  client_id varchar(64) not null unique,
  client_secret_hash varchar(64) not null,
  owner_id bigint not null references users (id),
  name text not null,
  description text not null default '',
  redirect_uris text not null, -- newline separated
  scopes text not null,        -- space separated
  webhook_url text,
  webhook_secret varchar(64),
  created_at bigint not null
);

create table oauth_codes (
  code_hash varchar(64) primary key,
  app_id bigint not null references apps (id),
  workspace_id bigint not null references workspaces (id),
  user_id bigint not null references users (id),
  redirect_uri text not null,
  scopes text not null,
  code_challenge varchar(128),
  expires_at bigint not null
);

create table installations (
  app_id bigint not null references apps (id),
  workspace_id bigint not null references workspaces (id),
  bot_user_id bigint not null references users (id),
  installed_by bigint not null references users (id),
  created_at bigint not null,
  primary key (app_id, workspace_id)
);
