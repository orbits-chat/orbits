-- The server credential is independent of every runner. Zero means local highlights only.
alter table server_policy add column llm_revision bigint not null default 0;
alter table server_policy add column llm_base_url varchar(2048) not null default 'https://api.openai.com/v1';
alter table server_policy add column llm_model varchar(256) not null default '';
alter table server_policy add column llm_key bytea;
alter table server_policy add column llm_since bigint not null default 0;
alter table server_policy add column llm_last_at bigint not null default 0;
alter table server_policy add column llm_last_ok boolean;

-- Latest source time of a discussion with at least two eligible messages, not membership or bot activity.
alter table workspace_recaps add column llm_input_at bigint not null default 0;
alter table workspace_recaps add column llm_attempt_at bigint not null default 0;
alter table workspace_recaps add column llm_summary bytea;
