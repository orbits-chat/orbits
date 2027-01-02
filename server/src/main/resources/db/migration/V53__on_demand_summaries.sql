-- Channels are summarized only when a member asks the workspace agent. Stop the automatic summaries and forget them.
-- The unused columns stay for the previous release, which may still be running during the rollout.
update server_policy set llm_since = 0, llm_last_at = 0, llm_last_ok = null;
update workspace_recaps set llm_summary = null, llm_input_at = 0, llm_attempt_at = 0;
delete from outbox where kind = 8;
