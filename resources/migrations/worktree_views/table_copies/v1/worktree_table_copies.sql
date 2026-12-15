create view v_worktree_table_copies as
select
    w.id as worktree_id,
    case when x.id is not null then x.active = true else b.active = true end as active,
    b.archived_at,
    coalesce(u.caveats, b.caveats) as caveats,
    b.created_at,
    coalesce(u.data_authority, b.data_authority) as data_authority,
    case when u.data_layer_set then u.data_layer else b.data_layer end as data_layer,
    case when u.data_source_set then u.data_source else b.data_source end as data_source,
    case when x.id is not null then x.database_require_filter = true else b.database_require_filter = true end as database_require_filter,
    b.db_id,
    case when x.id is not null then x.deactivated_at else b.deactivated_at end as deactivated_at,
    case when u.description_set then u.description else b.description end as description,
    coalesce(u.display_name, b.display_name) as display_name,
    coalesce(u.entity_type, b.entity_type) as entity_type,
    case when x.id is not null then x.estimated_row_count else b.estimated_row_count end as estimated_row_count,
    coalesce(u.field_order, b.field_order) as field_order,
    b.id,
    case when x.id is not null then x.initial_sync_status else b.initial_sync_status end as initial_sync_status,
    b.is_defective_duplicate,
    b.is_upload,
    case when x.id is not null then x.is_writable = true else b.is_writable = true end as is_writable,
    b.name,
    coalesce(u.owner_email, b.owner_email) as owner_email,
    coalesce(u.owner_user_id, b.owner_user_id) as owner_user_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    b.remapping_target_table_id,
    b.remapping_worktree_id,
    b.schema,
    case when u.show_in_getting_started is not null then u.show_in_getting_started = true else b.show_in_getting_started = true end as show_in_getting_started,
    b.transform_target,
    b.unique_table_helper,
    b.updated_at,
    b.view_count
from metabase_table b
cross join remote_sync_worktree w
left join metabase_table x on x.remapping_target_table_id = b.id and x.remapping_worktree_id = w.id
left join metabase_table_user_settings u on u.table_id = b.id and u.worktree_id = w.id and w.id <> 1
where b.remapping_worktree_id is null;
