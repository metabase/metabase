create view v_workspace_field as
select
    case when c.id is not null then true when tc.id is not null and b.parent_id is null then false else b.active = true end as active,
    coalesce(c.base_type, b.base_type) as base_type,
    b.caveats,
    case
        when c.id is null then b.coercion_strategy
        when d.effective_type is not null then d.coercion_strategy
        when c.base_type = b.base_type then b.coercion_strategy
    end as coercion_strategy,
    b.created_at,
    b.custom_position,
    b.data_sensitivity,
    case when c.id is not null then c.database_default else b.database_default end as database_default,
    b.database_indexed,
    case when c.id is not null then c.database_is_auto_increment = true else b.database_is_auto_increment = true end as database_is_auto_increment,
    case when c.id is not null then c.database_is_generated = true else b.database_is_generated = true end as database_is_generated,
    case when c.id is not null then c.database_is_nullable = true else b.database_is_nullable = true end as database_is_nullable,
    case when c.id is not null then c.database_is_pk = true else b.database_is_pk = true end as database_is_pk,
    case when c.id is not null then c.database_partitioned = true else b.database_partitioned = true end as database_partitioned,
    coalesce(c.database_position, b.database_position) as database_position,
    case when c.id is not null then c.database_required = true else b.database_required = true end as database_required,
    coalesce(c.database_type, b.database_type) as database_type,
    b.description,
    case when c.id is not null then c.dimension_interestingness else b.dimension_interestingness end as dimension_interestingness,
    b.display_name,
    case
        when c.id is null then b.effective_type
        when d.effective_type is not null then d.effective_type
        when c.base_type = b.base_type then b.effective_type
        else c.base_type
    end as effective_type,
    case when c.id is not null then c.fingerprint else b.fingerprint end as fingerprint,
    case when c.id is not null then c.fingerprint_version else b.fingerprint_version end as fingerprint_version,
    b.fk_target_field_id,
    case
        when c.id is null then b.has_field_values
        when d.has_field_values is not null then d.has_field_values
        when c.base_type = b.base_type then b.has_field_values
        else c.has_field_values
    end as has_field_values,
    b.id,
    b.is_defective_duplicate,
    b.json_unfolding,
    case when c.id is not null then c.last_analyzed else b.last_analyzed end as last_analyzed,
    coalesce(c.name, b.name) as name,
    b.nfc_path,
    b.parent_id,
    b.points_of_interest,
    b.position,
    case when c.id is not null then c.preview_display = true else b.preview_display = true end as preview_display,
    case
        when c.id is null then b.semantic_type
        when d.semantic_type_set then d.semantic_type
        when c.base_type = b.base_type and b.semantic_type is not null then b.semantic_type
        else c.semantic_type
    end as semantic_type,
    b.settings,
    b.table_id,
    b.unique_field_helper,
    b.updated_at,
    b.visibility_type
from metabase_field b
left join metabase_field_user_settings d on d.field_id = b.id and d.worktree_id = 1
left join metabase_field_workspace_copy c on c.field_id = b.id and c.worktree_id = 1
left join metabase_table_workspace_copy tc on tc.table_id = b.table_id and tc.worktree_id = 1;
