create table workspace_onboarding_grants (
  session_hash varchar(64) primary key references sessions (token_hash) on delete cascade,
  grant_hash varchar(64) not null unique,
  expires_at bigint not null,
  workspace_id bigint references workspaces (id) on delete cascade
);
create index workspace_onboarding_grants_workspace_idx on workspace_onboarding_grants (workspace_id);
