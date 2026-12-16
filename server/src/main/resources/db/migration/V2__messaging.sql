-- Edit/delete/reaction targets, so a delete can find and wipe the target's edits.
alter table events add column target_seq bigint;
create index events_target_idx on events (conversation_id, target_seq);

-- conversation_id is set when the upload is first attached; it is then readable by that conversation's members.
create table uploads (
  id bigint generated always as identity primary key,
  owner_id bigint not null references users (id),
  object_key varchar(64) not null,
  name text not null,
  mime text not null,
  size bigint not null,
  conversation_id bigint references conversations (id),
  created_at bigint not null
);
