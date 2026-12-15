create view v_worktree_field_copies as
select
    w.id as worktree_id,
    case when x.id is not null then x.active = true else b.active = true end as active,
    case when x.id is not null then x.base_type else b.base_type end as base_type,
    coalesce(u.caveats, b.caveats) as caveats,
    case when u.effective_type is not null then u.coercion_strategy
         when x.id is null then b.coercion_strategy
         when d.effective_type is not null then d.coercion_strategy
         when x.base_type = b.base_type then b.coercion_strategy
    end as coercion_strategy,
    b.created_at,
    coalesce(u.custom_position, b.custom_position) as custom_position,
    coalesce(u.data_sensitivity, b.data_sensitivity) as data_sensitivity,
    case when x.id is not null then x.database_default else b.database_default end as database_default,
    case when x.id is not null then x.database_indexed = true else b.database_indexed = true end as database_indexed,
    case when x.id is not null then x.database_is_auto_increment = true else b.database_is_auto_increment = true end as database_is_auto_increment,
    case when x.id is not null then x.database_is_generated = true else b.database_is_generated = true end as database_is_generated,
    case when x.id is not null then x.database_is_nullable = true else b.database_is_nullable = true end as database_is_nullable,
    case when x.id is not null then x.database_is_pk = true else b.database_is_pk = true end as database_is_pk,
    case when x.id is not null then x.database_partitioned = true else b.database_partitioned = true end as database_partitioned,
    case when x.id is not null then x.database_position else b.database_position end as database_position,
    case when x.id is not null then x.database_required = true else b.database_required = true end as database_required,
    case when x.id is not null then x.database_type else b.database_type end as database_type,
    case when u.description_set then u.description else b.description end as description,
    case when x.id is not null then x.dimension_interestingness else b.dimension_interestingness end as dimension_interestingness,
    coalesce(u.display_name, b.display_name) as display_name,
    case when u.effective_type is not null then u.effective_type
         when x.id is null then b.effective_type
         when d.effective_type is not null then d.effective_type
         when x.base_type = b.base_type then b.effective_type
         else x.base_type
    end as effective_type,
    case when x.id is not null then x.fingerprint else b.fingerprint end as fingerprint,
    case when x.id is not null then x.fingerprint_version else b.fingerprint_version end as fingerprint_version,
    case when u.fk_target_field_id_set then u.fk_target_field_id else b.fk_target_field_id end as fk_target_field_id,
    case when u.has_field_values is not null then u.has_field_values
         when x.id is null then b.has_field_values
         when d.has_field_values is not null then d.has_field_values
         when x.base_type = b.base_type then b.has_field_values
         else x.has_field_values
    end as has_field_values,
    b.id,
    b.is_defective_duplicate,
    case when u.json_unfolding is not null then u.json_unfolding = true else b.json_unfolding = true end as json_unfolding,
    case when x.id is not null then x.last_analyzed else b.last_analyzed end as last_analyzed,
    b.name,
    b.nfc_path,
    b.parent_id,
    coalesce(u.points_of_interest, b.points_of_interest) as points_of_interest,
    b.position,
    case when x.id is not null then x.preview_display = true else b.preview_display = true end as preview_display,
    b.remapping_target_field_id,
    b.remapping_worktree_id,
    case when u.semantic_type_set then u.semantic_type
         when x.id is null then b.semantic_type
         when d.semantic_type_set then d.semantic_type
         when x.base_type = b.base_type and b.semantic_type is not null then b.semantic_type
         else x.semantic_type
    end as semantic_type,
    coalesce(u.settings, b.settings) as settings,
    b.table_id,
    b.unique_field_helper,
    b.updated_at,
    coalesce(u.visibility_type, b.visibility_type) as visibility_type,
    b.fk_target_field_id as field_fk_target_field_id,
    u.fk_target_field_id as settings_fk_target_field_id
from metabase_field b
cross join remote_sync_worktree w
left join metabase_field x on x.remapping_target_field_id = b.id and x.remapping_worktree_id = w.id
left join metabase_field_user_settings d on d.field_id = b.id and d.worktree_id = 1
left join metabase_field_user_settings u on u.field_id = b.id and u.worktree_id = w.id and w.id <> 1
where b.remapping_worktree_id is null;
