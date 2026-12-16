-- Mentions of users in plain messages (and mentions added by edits), for mention badges and counts.
create table event_mentions (
  conversation_id bigint not null,
  seq bigint not null,
  user_id bigint not null,
  primary key (conversation_id, seq, user_id)
);
create index event_mentions_user_idx on event_mentions (user_id, conversation_id, seq);
