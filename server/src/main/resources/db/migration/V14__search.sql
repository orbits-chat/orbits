-- Message search (docs/search.md). One row per message in a plain conversation, holding its current tokens
-- (built by the server: words, and bigrams for CJK scripts). E2EE conversations are never indexed.
create table search_docs (
  conversation_id bigint not null references conversations (id),
  seq bigint not null,
  workspace_id bigint not null,
  sender_id bigint not null,
  created_at bigint not null,
  thread_root_seq bigint not null default 0,
  tokens text not null,
  primary key (conversation_id, seq)
);
create index search_docs_time_idx on search_docs (workspace_id, created_at);

-- How far each conversation's events are reflected in search_docs; the backfill catches up from here.
alter table conversations add column search_seq bigint not null default 0;

-- [jooq ignore start]
-- The tokens are taken as lexemes as they are (no text parser, so no locale decides what a Korean word is).
create index search_docs_tokens_idx on search_docs using gin (array_to_tsvector(string_to_array(tokens, ' ')));
-- [jooq ignore stop]
