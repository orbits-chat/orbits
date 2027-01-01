-- A server-owned DM identity, never a runner assignment, bot token or paid seat.
create table workspace_assistants (
    workspace_id bigint primary key references workspaces(id) on delete cascade,
    user_id bigint not null unique references users(id),
    device_id bigint not null references devices(id)
);

-- Permission to summarize public channels does not cover questions or directory data.
alter table server_policy add column llm_answers_since bigint not null default 0;

-- Answer-only changes must not invalidate V48 summary bindings or pending summary jobs.
alter table server_policy add column llm_summary_revision bigint not null default 0;
update server_policy set llm_summary_revision = llm_revision;
