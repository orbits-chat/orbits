create table app_registrations (
  request_hash varchar(64) primary key,
  expires_at bigint not null
);
create index app_registrations_expires_at on app_registrations (expires_at);
