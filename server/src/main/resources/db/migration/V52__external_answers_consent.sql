-- The provider this person agreed to send workspace questions to; '' = declined, null = not asked yet.
alter table users add column external_answers varchar(255);
