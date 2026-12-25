-- ORB-50: each member's own message style for a conversation (orbits.v1.MessageStyle; 0 = the client's default).
alter table members add column message_style smallint not null default 0;
