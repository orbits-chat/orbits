create table app_settings_codes (
  code_hash varchar(64) primary key,
  bot_user_id bigint not null references bots (user_id) on delete cascade,
  user_id bigint not null references users (id) on delete cascade,
  expires_at bigint not null
);
create index app_settings_codes_bot_idx on app_settings_codes (bot_user_id);
