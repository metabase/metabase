create or replace view v_worktree_table as
select
    w.id as worktree_id,
    case when coalesce(r.to_table_id, m.to_table_id) is not null or b.active then true else false end as active,
    b.archived_at,
    coalesce(u.caveats, b.caveats) as caveats,
    b.created_at,
    coalesce(u.data_authority, b.data_authority) as data_authority,
    case when u.data_layer_set then u.data_layer else b.data_layer end as data_layer,
    case when u.data_source_set then u.data_source else b.data_source end as data_source,
    s.database_require_filter,
    b.db_id,
    case when coalesce(r.to_table_id, m.to_table_id) is null then b.deactivated_at end as deactivated_at,
    case when u.description_set then u.description else b.description end as description,
    coalesce(u.display_name, b.display_name) as display_name,
    coalesce(u.entity_type, b.entity_type) as entity_type,
    s.estimated_row_count,
    coalesce(u.field_order, b.field_order) as field_order,
    b.id,
    s.initial_sync_status,
    b.is_defective_duplicate,
    b.is_upload,
    s.is_writable,
    b.name,
    coalesce(u.owner_email, b.owner_email) as owner_email,
    coalesce(u.owner_user_id, b.owner_user_id) as owner_user_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    b.schema,
    case when coalesce(u.show_in_getting_started, b.show_in_getting_started) then true else false end as show_in_getting_started,
    b.transform_target,
    b.unique_table_helper,
    b.updated_at,
    b.view_count
from metabase_table b
cross join remote_sync_worktree w
left join metabase_table_user_settings u on u.table_id = b.id and u.worktree_id = w.id
left join table_remapping r on r.from_table_id = b.id and r.worktree_id = w.id
left join table_remapping m on m.from_table_id = b.id and m.worktree_id = 1 and r.id is null
left join metabase_table s on s.id = coalesce(r.to_table_id, m.to_table_id, b.id);
