-- Keys the server generates for itself on first start, e.g. its VAPID key pair for Web Push.
create table server_keys (
  name varchar(64) primary key,
  private_key bytea not null,
  public_key bytea not null,
  created_at bigint not null
);
