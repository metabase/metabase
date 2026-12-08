create or replace view v_worktree_field as
select
    w.id as worktree_id,
    case when c.id is not null then c.active + 0 when tc.id is not null and b.parent_id is null then 0 else b.active + 0 end as active,
    coalesce(c.base_type, b.base_type) as base_type,
    coalesce(u.caveats, b.caveats) as caveats,
    case
        when u.effective_type is not null then u.coercion_strategy
        when c.id is null or c.base_type = b.base_type then b.coercion_strategy
    end as coercion_strategy,
    b.created_at,
    coalesce(u.custom_position, b.custom_position) as custom_position,
    coalesce(u.data_sensitivity, b.data_sensitivity) as data_sensitivity,
    b.database_default,
    b.database_indexed,
    b.database_is_auto_increment,
    b.database_is_generated,
    b.database_is_nullable,
    b.database_is_pk,
    b.database_partitioned,
    coalesce(c.database_position, b.database_position) as database_position,
    b.database_required,
    coalesce(c.database_type, b.database_type) as database_type,
    case when u.description_set then u.description else b.description end as description,
    b.dimension_interestingness,
    coalesce(u.display_name, b.display_name) as display_name,
    case
        when u.effective_type is not null then u.effective_type
        when c.id is null or c.base_type = b.base_type then b.effective_type
        else c.base_type
    end as effective_type,
    b.fingerprint,
    b.fingerprint_version,
    case when u.fk_target_field_id_set then u.fk_target_field_id else b.fk_target_field_id end as fk_target_field_id,
    coalesce(u.has_field_values, b.has_field_values) as has_field_values,
    b.id,
    b.is_defective_duplicate,
    coalesce(u.json_unfolding, b.json_unfolding) as json_unfolding,
    b.last_analyzed,
    coalesce(c.name, b.name) as name,
    b.nfc_path,
    b.parent_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    b.position,
    b.preview_display,
    case when u.semantic_type_set then u.semantic_type else b.semantic_type end as semantic_type,
    coalesce(u.settings, b.settings) as settings,
    b.table_id,
    b.unique_field_helper,
    b.updated_at,
    coalesce(u.visibility_type, b.visibility_type) as visibility_type,
    b.fk_target_field_id as field_fk_target_field_id,
    u.fk_target_field_id as settings_fk_target_field_id
from metabase_field b
cross join remote_sync_worktree w
left join metabase_field_user_settings u on u.field_id = b.id and u.worktree_id = w.id
left join metabase_field_workspace_copy c on c.field_id = b.id and c.worktree_id = w.id
left join metabase_table_workspace_copy tc on tc.table_id = b.table_id and tc.worktree_id = w.id;
