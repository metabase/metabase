drop view if exists v_subscriptions;

create or replace view v_subscriptions as
-- TODO: debug why this subquery doesn't work when run from Liquibase
-- with agg_recipients as (
--     select
--         pulse_channel_id,
--         listagg(core_user.email,',') as recipients
--     from pulse_channel_recipient
--         left join core_user on pulse_channel_recipient.user_id = core_user.id
--     group by pulse_channel_id
-- )
select
    pulse.id as entity_id,
    'pulse_' || pulse.id as entity_qualified_id,
    pulse.created_at,
    pulse.updated_at,
    creator_id,
    archived,
    'dashboard_' || dashboard_id as dashboard_qualified_id,
    pulse_channel.schedule_type,
    pulse_channel.schedule_day,
    pulse_channel.schedule_hour,
    channel_type as recipient_type,
    NULL as recipients,
--     agg_recipients.recipients,
    cast(null as varchar) as recipient_external,
    parameters
    from pulse
        left join pulse_channel on pulse.id = pulse_channel.pulse_id
--        left join agg_recipients on pulse_channel.id = agg_recipients.pulse_channel_id
    where alert_condition is null
        and not exists (select 1 from notification_dashboard nd where nd.legacy_pulse_id = pulse.id)
union all
select
    n.id as entity_id,
    'notification_' || n.id as entity_qualified_id,
    n.created_at,
    n.updated_at,
    n.creator_id,
    not n.active as archived,
    'dashboard_' || nd.dashboard_id as dashboard_qualified_id,
    case
        when ns.ui_display_type = 'cron/raw' then 'custom'
        when REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ ([^ ]+)', 1, 1, '', 1) = '*' or
             REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ ([^ ]+)', 1, 1, '', 1), '^[0-9]+/[0-9]+$') then 'by the minute'
        when REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) != '*' and
             (REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) = '?' or
              REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^[0-9]#1$') or
              REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^[0-9]L$')) then 'monthly'
        when REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) != '?' and
             REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) != '*' then 'weekly'
        when REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) != '*' then 'daily'
        else 'hourly'
    end as schedule_type,
    case
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^1') then 'sun'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^2') then 'mon'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^3') then 'tue'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^4') then 'wed'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^5') then 'thu'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^6') then 'fri'
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ [^ ]+ [^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^7') then 'sat'
        else null
    end as schedule_day,
    case
        when REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) = '*' then null
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^[0-9]+$') then
            cast(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1) as integer)
        when REGEXP_LIKE(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^[0-9]+/[0-9]+$') then
            cast(REGEXP_SUBSTR(REGEXP_SUBSTR(ns.cron_schedule, '^[^ ]+ [^ ]+ ([^ ]+)', 1, 1, '', 1), '^([0-9]+)/[0-9]+$', 1, 1, '', 1) as integer)
        else null
    end as schedule_hour,
    replace(nh.channel_type, 'channel/', '') as recipient_type,
    (select GROUP_CONCAT(cu.email)
     from notification_recipient nr
     left join core_user cu on nr.user_id = cu.id and nr.type = 'notification-recipient/user'
     where nr.notification_handler_id = nh.id) as recipients,
    cast(null as varchar) as recipient_external,
    nd.parameters
from notification n
join notification_dashboard nd on n.payload_id = nd.id
join notification_subscription ns on n.id = ns.notification_id
left join notification_handler nh on n.id = nh.notification_id
where n.payload_type = 'notification/dashboard'
and ns.type = 'notification-subscription/cron'
