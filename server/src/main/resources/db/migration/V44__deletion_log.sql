-- What was erased, by internal id only, so a restored backup can erase it again before serving (docs/operations.md).
create table deletion_log (
  id uuid primary key default gen_random_uuid(),
  at bigint not null,
  kind smallint not null, -- 1 account, 2 workspace, 3 conversation, 4 message or edit
  target bigint not null, -- user, workspace or conversation id
  seq bigint not null default 0
);
create index deletion_log_at on deletion_log (at);

-- Travels with every backup of this database: a log copied from another server must never be replayed here.
create table deletion_log_origin (id uuid not null default gen_random_uuid());
-- [jooq ignore start]
insert into deletion_log_origin default values;
-- [jooq ignore stop]
