-- Per-thread read marks (MarkRead.thread_root_seq). Removed with the membership they belong to.
create table thread_reads (
  conversation_id bigint not null,
  user_id bigint not null,
  root_seq bigint not null,
  last_read_seq bigint not null,
  primary key (conversation_id, user_id, root_seq),
  foreign key (conversation_id, user_id) references members (conversation_id, user_id) on delete cascade
);
