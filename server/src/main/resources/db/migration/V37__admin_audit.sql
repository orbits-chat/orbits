-- No cascading references: removing a user or workspace must not erase its audit trail.
create table admin_audit (
  id bigint generated always as identity primary key,
  occurred_at bigint not null,
  actor_id bigint not null,
  source_ip varchar(45),
  action varchar(64) not null,
  resource_id bigint,
  subject_id bigint,
  returned_user_ids text,
  status smallint
);
create index admin_audit_time on admin_audit (occurred_at);
create index admin_audit_actor_time on admin_audit (actor_id, occurred_at);
