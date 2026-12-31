-- One durable reservation per agent, action kind and destination, not a copy of the message.
create table agent_activity (
    agent_id bigint not null references workspace_agents(user_id) on delete cascade,
    kind varchar(12) not null,
    target_id bigint not null,
    slot bigint not null,
    claimed_at bigint not null,
    revision bigint not null,
    delivered boolean not null default false,
    primary key (agent_id, kind, target_id)
);
