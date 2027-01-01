-- Each approval reserves one runner seat for a specific member and model.
create table personal_agent_grants (
    workspace_id bigint not null,
    owner_id bigint not null,
    runner_id bigint not null references agent_runners(id) on delete cascade,
    model varchar(256) not null,
    model_url varchar(2048) not null,
    primary key (workspace_id, owner_id),
    foreign key (workspace_id, owner_id) references workspace_members(workspace_id, user_id) on delete cascade
);
alter table workspace_agents add column owner_id bigint;
alter table workspace_agents add unique (workspace_id, owner_id);
alter table workspace_agents add foreign key (workspace_id, owner_id) references personal_agent_grants(workspace_id, owner_id) on delete cascade;

-- The server agent has no runner, token, DM or channel membership. Zero means off.
alter table server_policy add column workspace_agent_since bigint not null default 0;
create table workspace_recaps (
    conversation_id bigint primary key references conversations(id) on delete cascade,
    through_seq bigint not null,
    updated_at bigint not null,
    importance integer not null,
    highlights bytea not null -- ranked event references only, never a copy of the text
);
