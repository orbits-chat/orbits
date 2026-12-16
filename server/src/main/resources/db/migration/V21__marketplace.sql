-- docs/marketplace.md: apps described by a manifest, registered by themselves, offered per server or workspace.
alter table apps alter column owner_id drop not null;   -- manifest apps belong to their origin, not an account
alter table apps add column level smallint not null default 1;   -- AppLevel: 1 developer, 2 server, 3 workspace, 4 global
alter table apps add column workspace_id bigint;                 -- WORKSPACE apps
alter table apps add column manifest_url varchar(2000);
alter table apps add column manifest_id varchar(200);
alter table apps add column manifest text;                        -- the last manifest fetched, as JSON
create unique index apps_manifest_idx on apps (manifest_id);
