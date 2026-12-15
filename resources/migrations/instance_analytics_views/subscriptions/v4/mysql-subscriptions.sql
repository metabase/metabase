drop view if exists v_subscriptions;

create or replace 
SQL SECURITY INVOKER 
view v_subscriptions as
with agg_recipients as (
    select
        pulse_channel_id,
        group_concat(core_user.email) as recipients
    from pulse_channel_recipient
        left join core_user on pulse_channel_recipient.user_id = core_user.id
    group by pulse_channel_id
),
parsed_cron as (
    select
        n.id,
        ns.cron_schedule,
        ns.ui_display_type,
        substring_index(substring_index(ns.cron_schedule, ' ', 2), ' ', -1) as minutes,
        substring_index(substring_index(ns.cron_schedule, ' ', 3), ' ', -1) as hours,
        substring_index(substring_index(ns.cron_schedule, ' ', 4), ' ', -1) as day_of_month,
        substring_index(substring_index(ns.cron_schedule, ' ', 6), ' ', -1) as day_of_week
    from notification n
    join notification_subscription ns on n.id = ns.notification_id
    where n.payload_type = 'notification/dashboard'
    and ns.type = 'notification-subscription/cron'
),
schedule_info as (
    select
        id,
        case
            when ui_display_type = 'cron/raw' then 'custom'
            when minutes REGEXP '^\\*$' or minutes REGEXP '^[0-9]+/[0-9]+$' then 'by the minute'
            when day_of_month != '*' and
                 (day_of_week = '?' or
                  day_of_week REGEXP '^[0-9]#1$' or
                  day_of_week REGEXP '^[0-9]L$') then 'monthly'
            when day_of_week != '?' and day_of_week != '*' then 'weekly'
            when hours != '*' then 'daily'
            else 'hourly'
        end as schedule_type,
        case
            when day_of_week REGEXP '^1' then 'sun'
            when day_of_week REGEXP '^2' then 'mon'
            when day_of_week REGEXP '^3' then 'tue'
            when day_of_week REGEXP '^4' then 'wed'
            when day_of_week REGEXP '^5' then 'thu'
            when day_of_week REGEXP '^6' then 'fri'
            when day_of_week REGEXP '^7' then 'sat'
            else null
        end as schedule_day,
        case
            when hours = '*' then null
            when hours REGEXP '^[0-9]+$' then cast(hours as signed)
            when hours REGEXP '^([0-9]+)/[0-9]+$' then cast(substring_index(hours, '/', 1) as signed)
            else null
        end as schedule_hour
    from parsed_cron
),
agg_notification_recipients as (
    select
        nr.notification_handler_id,
        group_concat(cu.email) as recipients
    from notification_recipient nr
    left join core_user cu on nr.user_id = cu.id and nr.type = 'notification-recipient/user'
    group by nr.notification_handler_id
)
select
    pulse.id as entity_id,
    concat('pulse_', pulse.id) as entity_qualified_id,
    pulse.created_at,
    pulse.updated_at,
    creator_id,
    cast(archived as unsigned) as archived,
    concat('dashboard_', dashboard_id) as dashboard_qualified_id,
    pulse_channel.schedule_type,
    pulse_channel.schedule_day,
    pulse_channel.schedule_hour,
    channel_type as recipient_type,
    agg_recipients.recipients,
    cast(null as char) as recipient_external,
    parameters
    from pulse
        left join pulse_channel on pulse.id = pulse_channel.pulse_id
        left join agg_recipients on pulse_channel.id = agg_recipients.pulse_channel_id
    where alert_condition is null
        and not exists (select 1 from notification_dashboard nd where nd.legacy_pulse_id = pulse.id)
union all
select
    n.id as entity_id,
    concat('notification_', n.id) as entity_qualified_id,
    n.created_at,
    n.updated_at,
    n.creator_id,
    cast(not n.active as unsigned) as archived,
    concat('dashboard_', nd.dashboard_id) as dashboard_qualified_id,
    si.schedule_type,
    si.schedule_day,
    si.schedule_hour,
    replace(nh.channel_type, 'channel/', '') as recipient_type,
    anr.recipients,
    cast(null as char) as recipient_external,
    nd.parameters
    from notification n
        join notification_dashboard nd on n.payload_id = nd.id
        join schedule_info si on n.id = si.id
        left join notification_handler nh on n.id = nh.notification_id
        left join agg_notification_recipients anr on nh.id = anr.notification_handler_id
    where n.payload_type = 'notification/dashboard'
