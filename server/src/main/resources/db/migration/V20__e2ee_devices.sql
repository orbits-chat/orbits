-- docs/e2ee-devices.md: one identity (MLS signature) key per device for its whole life, and join requests from
-- devices of conversation members that are not in the MLS group.
alter table devices add column signature_key bytea;

create table join_requests (
  conversation_id bigint not null references conversations (id),
  device_id bigint not null references devices (id),
  user_id bigint not null,
  created_at bigint not null,
  primary key (conversation_id, device_id)
);
