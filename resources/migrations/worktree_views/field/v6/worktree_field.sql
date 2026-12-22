create or replace view v_worktree_field as
select
    w.id as worktree_id,
    case when s.active and (coalesce(r.to_table_id, m.to_table_id) is null or x.id is not null) then true else false end as active,
    s.base_type,
    coalesce(u.caveats, b.caveats) as caveats,
    case when u.effective_type is not null then u.coercion_strategy
         when b.active and b.base_type = s.base_type then b.coercion_strategy
         else s.coercion_strategy end as coercion_strategy,
    b.created_at,
    coalesce(u.custom_position, b.custom_position) as custom_position,
    case when u.data_sensitivity is not null then u.data_sensitivity
         when b.active and b.base_type = s.base_type then b.data_sensitivity
         else s.data_sensitivity end as data_sensitivity,
    s.database_default,
    s.database_indexed,
    s.database_is_auto_increment,
    s.database_is_generated,
    s.database_is_nullable,
    s.database_is_pk,
    s.database_partitioned,
    s.database_position,
    s.database_required,
    s.database_type,
    case when u.description_set then u.description else b.description end as description,
    s.dimension_interestingness,
    coalesce(u.display_name, b.display_name) as display_name,
    case when u.effective_type is not null then u.effective_type
         when b.active and b.base_type = s.base_type then b.effective_type
         else s.effective_type end as effective_type,
    s.fingerprint,
    s.fingerprint_version,
    case when u.fk_target_field_id_set then u.fk_target_field_id else b.fk_target_field_id end as fk_target_field_id,
    case when u.has_field_values is not null then u.has_field_values
         when b.active and b.base_type = s.base_type then b.has_field_values
         else s.has_field_values end as has_field_values,
    b.id,
    b.is_defective_duplicate,
    case when coalesce(u.json_unfolding, b.json_unfolding) then true else false end as json_unfolding,
    s.last_analyzed,
    b.name,
    b.nfc_path,
    b.parent_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    s.position,
    b.preview_display,
    case when u.semantic_type_set then u.semantic_type
         when b.active and b.base_type = s.base_type then b.semantic_type
         else s.semantic_type end as semantic_type,
    coalesce(u.settings, b.settings) as settings,
    b.table_id,
    b.unique_field_helper,
    b.updated_at,
    coalesce(u.visibility_type, b.visibility_type) as visibility_type,
    b.fk_target_field_id as field_fk_target_field_id,
    u.fk_target_field_id as settings_fk_target_field_id,
    s.fingerprint_origin,
    s.id as source_field_id
from metabase_field b
cross join remote_sync_worktree w
left join metabase_field_user_settings u on u.field_id = b.id and u.worktree_id = w.id
left join table_remapping r on r.from_table_id = b.table_id and r.worktree_id = w.id
left join table_remapping m on m.from_table_id = b.table_id and m.worktree_id = 1 and r.id is null
left join metabase_field x on x.table_id = coalesce(r.to_table_id, m.to_table_id) and x.name = b.name and x.unique_field_helper = 0 and b.unique_field_helper = 0
left join metabase_field s on s.id = coalesce(x.id, b.id);
