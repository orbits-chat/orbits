-- Codes already exchanged, with the token each one issued: a replayed code revokes that token (RFC 6749 4.1.2).
-- Kept for a day; codes themselves live 10 minutes.
create table oauth_used_codes (
  code_hash varchar(64) primary key,
  token_hash varchar(64) not null,
  used_at bigint not null
);
