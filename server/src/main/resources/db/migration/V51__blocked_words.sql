-- One word or phrase per line, managed by server admins. Empty means no filtering.
alter table server_policy add column blocked_words text not null default '';
