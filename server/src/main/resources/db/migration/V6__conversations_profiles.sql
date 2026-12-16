alter table conversations add column archived boolean not null default false;

-- Plain thread replies, so a thread can be read without scanning the timeline.
alter table events add column thread_root_seq bigint;
create index events_thread_idx on events (conversation_id, thread_root_seq);

-- Per-workspace profiles (D10). Removed with the membership.
create table workspace_profiles (
  workspace_id bigint not null,
  user_id bigint not null,
  display_name text not null default '',
  title text not null default '',
  avatar_upload_id bigint,
  updated_at bigint not null,
  primary key (workspace_id, user_id),
  foreign key (workspace_id, user_id) references workspace_members (workspace_id, user_id) on delete cascade
);

-- Avatars are readable by everyone who shares a workspace with their owner.
alter table uploads add column avatar boolean not null default false;
