-- The language of an account's mail and notifications (I18n.kt); null = the server's default.
alter table users add column locale varchar(16);
