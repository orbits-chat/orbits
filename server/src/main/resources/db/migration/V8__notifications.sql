-- docs/notifications.md. One push registration per device; the address is opaque to core.
create table push_registrations (
  device_id bigint primary key references devices (id),
  user_id bigint not null references users (id),
  channel smallint not null,
  address text not null,
  app_id text not null default '',
  gateway_url text not null default '',
  p256dh bytea,
  auth bytea,
  created_at bigint not null
);
create index push_registrations_user_idx on push_registrations (user_id);

create table notification_settings (
  user_id bigint primary key references users (id),
  badge smallint not null default 0,
  hide_previews boolean not null default false,
  paused_until bigint not null default 0,
  dnd_enabled boolean not null default false,
  dnd_start int not null default 0,
  dnd_end int not null default 0,
  dnd_time_zone text not null default 'UTC',
  reactions boolean not null default false,
  email_digest boolean not null default false,
  updated_at bigint not null
);

-- Per-workspace defaults (scope 1) and per-conversation overrides (scope 2).
create table notification_levels (
  user_id bigint not null references users (id),
  scope smallint not null,
  scope_id bigint not null,
  level smallint not null,
  primary key (user_id, scope, scope_id)
);
