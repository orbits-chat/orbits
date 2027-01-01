-- Last name-only inventory reported by the paired runner, never provider URLs or secrets.
alter table agent_runners add column tool_catalog bytea;
