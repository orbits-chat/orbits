-- Sidebar ordering, unread counts and previews (ListConversations).
alter table conversations add column last_activity_at bigint not null default 0;
update conversations set last_activity_at = created_at;
create index conversations_activity_idx on conversations (last_activity_at);

alter table events add column sender_id bigint;
-- Counts as a message for unread counts and previews: a top-level plain message, or any ciphertext.
alter table events add column message boolean not null default false;
