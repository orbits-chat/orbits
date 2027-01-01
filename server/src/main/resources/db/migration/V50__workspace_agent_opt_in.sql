-- The server switch makes the workspace agent available; each workspace turns it on. Zero means off, also for existing
-- workspaces: their messages may reach the external model only after an administrator of theirs agreed.
alter table workspaces add column agent_since bigint not null default 0;
