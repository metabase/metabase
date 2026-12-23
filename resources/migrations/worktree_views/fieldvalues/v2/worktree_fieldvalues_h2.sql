create or replace view v_worktree_fieldvalues as
select
    w.id as worktree_id,
    v.created_at,
    b.id as field_id,
    v.has_more_values,
    v.hash_key,
    v.human_readable_values,
    v.id,
    v.last_scanned_at,
    v.last_used_at,
    v.type,
    v.updated_at,
    v."VALUES"
from metabase_field b
cross join remote_sync_worktree w
left join table_remapping c on c.to_table_id = b.table_id and c.worktree_id in (w.id, 1)
left join table_remapping r on r.from_table_id = b.table_id and r.worktree_id = w.id
left join table_remapping m on m.from_table_id = b.table_id and m.worktree_id = 1 and r.id is null
left join metabase_field x on x.table_id = coalesce(r.to_table_id, m.to_table_id) and x.name = b.name and x.unique_field_helper = 0 and b.unique_field_helper = 0
join metabase_fieldvalues v on v.field_id = coalesce(x.id, b.id)
where c.id is null;
