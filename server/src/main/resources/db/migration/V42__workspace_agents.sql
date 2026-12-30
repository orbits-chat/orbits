alter table server_policy add column agents_disabled boolean not null default false;
alter table users add column is_agent boolean not null default false;

create table agent_runners (
    id bigint generated always as identity primary key,
    workspace_id bigint not null references workspaces(id) on delete cascade,
    name varchar(80) not null,
    pairing_hash varchar(64) unique,
    expires_at bigint not null,
    token_hash varchar(64) unique,
    public_key bytea,
    last_seen bigint not null default 0,
    revision bigint not null default 1,
    unique(workspace_id, name)
);

-- Agents have a device for message identity, but no normal bot or user session.
create table workspace_agents (
    user_id bigint primary key references users(id),
    workspace_id bigint not null references workspaces(id) on delete cascade,
    device_id bigint not null references devices(id),
    runner_id bigint references agent_runners(id) on delete set null,
    revision bigint not null default 1,
    spec bytea not null
);
create index workspace_agents_ws on workspace_agents(workspace_id);
create index workspace_agents_runner on workspace_agents(runner_id);
