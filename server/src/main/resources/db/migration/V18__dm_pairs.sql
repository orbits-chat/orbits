-- One DM per pair of people per workspace (and per e2ee setting): "min:max" user ids, plus ":e" for E2EE.
alter table conversations add column dm_key varchar(64);
create unique index conversations_dm_idx on conversations (workspace_id, dm_key);

-- [jooq ignore start]
-- Existing DMs: the oldest per pair takes the key; later duplicates stay as ordinary conversations.
with pairs as (
  select c.id, c.workspace_id,
         min(m.user_id) || ':' || max(m.user_id) || case when c.e2ee then ':e' else '' end as key, count(*) as n
  from conversations c join members m on m.conversation_id = c.id
  where c.kind = 1
  group by c.id
), ranked as (
  select id, key, row_number() over (partition by workspace_id, key order by id) as r from pairs where n = 2
)
update conversations set dm_key = ranked.key from ranked where conversations.id = ranked.id and ranked.r = 1;
-- [jooq ignore stop]
