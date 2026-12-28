create or replace view v_worktree_table as
select
    w.id as worktree_id,
    b.active,
    b.archived_at,
    coalesce(u.caveats, b.caveats) as caveats,
    b.created_at,
    coalesce(u.data_authority, b.data_authority) as data_authority,
    case when u.data_layer_set then u.data_layer else b.data_layer end as data_layer,
    case when u.data_source_set then u.data_source else b.data_source end as data_source,
    b.database_require_filter,
    b.db_id,
    b.deactivated_at,
    case when u.description_set then u.description else b.description end as description,
    coalesce(u.display_name, n.display_name) as display_name,
    coalesce(u.entity_type, b.entity_type) as entity_type,
    b.estimated_row_count,
    coalesce(u.field_order, b.field_order) as field_order,
    b.id,
    b.initial_sync_status,
    b.is_defective_duplicate,
    b.is_upload,
    b.is_writable,
    n.name,
    coalesce(u.owner_email, b.owner_email) as owner_email,
    coalesce(u.owner_user_id, b.owner_user_id) as owner_user_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    n.schema,
    case when coalesce(u.show_in_getting_started, b.show_in_getting_started) then true else false end as show_in_getting_started,
    b.transform_target,
    n.unique_table_helper,
    b.updated_at,
    b.view_count
from metabase_table b
cross join remote_sync_worktree w
left join metabase_table_user_settings u on u.table_id = b.id and u.worktree_id = w.id
left join remote_sync_table_remapping replaced on replaced.from_table_id = b.id and replaced.worktree_id = w.id
left join remote_sync_table_remapping r on r.to_table_id = b.id and r.worktree_id = w.id
left join metabase_table n on n.id = coalesce(r.from_table_id, b.id)
where replaced.from_table_id is null
  and (r.to_table_id is not null
       or not exists (select 1 from remote_sync_table_remapping other where other.to_table_id = b.id));
