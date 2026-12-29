-- [jooq ignore start]
alter table abuse_reports add column workspace_id bigint;
update abuse_reports r set workspace_id=c.workspace_id from conversations c where c.id=r.conversation_id;
create index abuse_reports_workspace on abuse_reports(workspace_id,id desc) where workspace_id is not null;

-- Zero is the server-wide destination. A disabled row overrides the environment fallback.
create table report_notifications (
    scope_id bigint primary key check (scope_id >= 0),
    channel_id bigint not null,
    token_hash text not null,
    revision bigint generated always as identity unique
);
-- [jooq ignore stop]
