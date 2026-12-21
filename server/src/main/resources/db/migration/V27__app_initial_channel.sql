-- Bind the optional channel and event attribution to this single approval, not to the token exchange request.
alter table oauth_codes add column initial_channel_id bigint;
alter table oauth_codes add column approver_device_id bigint;
