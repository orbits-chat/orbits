-- MLS delivery service (D7). The server stores MLS bytes without reading them.
alter table conversations add column mls_epoch bigint not null default 0;

create table key_packages (
  id bigint generated always as identity primary key,
  device_id bigint not null references devices (id),
  data bytea not null,
  last_resort boolean not null default false,
  created_at bigint not null
);
create index key_packages_device_idx on key_packages (device_id);

create table mls_welcomes (
  id bigint generated always as identity primary key,
  device_id bigint not null references devices (id),
  conversation_id bigint not null references conversations (id),
  epoch bigint not null,
  data bytea not null,
  created_at bigint not null
);
create index mls_welcomes_device_idx on mls_welcomes (device_id);

-- The event an upload is attached to, so deleting or redacting that event deletes the file.
alter table uploads add column event_seq bigint;
