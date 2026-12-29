-- Accepted at users.created_at. No inferred acceptance for existing or independent-server accounts.
alter table users add column signup_agreement text;
