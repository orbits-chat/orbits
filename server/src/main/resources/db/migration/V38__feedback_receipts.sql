-- Keep legacy rows and columns for upgrades. New submissions have no account or workspace link.
alter table feedback alter column user_id drop not null;
alter table feedback add column receipt_id varchar(36) not null default cast(gen_random_uuid() as varchar(36));
create unique index feedback_receipt_idx on feedback (receipt_id);
