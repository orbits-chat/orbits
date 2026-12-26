-- The latest PWA release announced by the release webhook. One row per server database.
create table pwa_release (
    singleton boolean primary key default true check (singleton),
    version varchar(29) not null
);
