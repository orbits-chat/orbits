create table abuse_reports (
  id bigint generated always as identity primary key,
  reporter_id bigint not null,
  subject_id bigint not null check (subject_id <> reporter_id),
  conversation_id bigint not null,
  seq bigint not null,
  reason text not null,
  details text not null,
  evidence text,
  created_at bigint not null,
  decision text not null default 'open',
  note text not null default '',
  reviewer_id bigint,
  closed_at bigint,
  check ((conversation_id = 0 and seq = 0 and evidence is null) or (conversation_id > 0 and seq > 0))
);
-- [jooq ignore start]
create unique index abuse_reports_pending on abuse_reports(reporter_id,subject_id,conversation_id,seq) where closed_at is null;
create index abuse_reports_reporter on abuse_reports(reporter_id,id);
create index abuse_reports_warnings on abuse_reports(subject_id,id) where decision='warned';
create index abuse_reports_expiry on abuse_reports(closed_at);
-- [jooq ignore stop]
