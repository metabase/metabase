import { jt } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import type { ConformanceTableNoteProps } from "metabase/plugins";
import { Anchor, Text } from "metabase/ui";
import { useListDatabaseConformanceGroupsQuery } from "metabase-enterprise/api";

import { getDataModelUrl } from "../../hooks/use-open-declaration";

/**
 * Says which sharded schema the table is a part of, with a link to the group of that table. Renders nothing for a
 * table that is not in a SHARD group, and until the groups of its database have loaded.
 */
export function TableNote({ table, page }: ConformanceTableNoteProps) {
  const shardGroupId = table.conformance_group?.tenant_group?.id;
  const { data } = useListDatabaseConformanceGroupsQuery(table.db_id, {
    skip: shardGroupId == null,
  });
  const group = data?.groups.find(({ id }) => id === shardGroupId);

  if (group == null || group.canonical_table_id == null) {
    return null;
  }

  // the title of the shards: the label of the set of schemas, such as `tenant_*`
  const schemaSet = data?.schema_sets.find(({ group_ids }) =>
    group_ids.includes(group.id),
  );
  const title = schemaSet?.label ?? group.name_template;
  const url = getDataModelUrl(page, {
    databaseId: table.db_id,
    schemaName: group.canonical_schema ?? undefined,
    tableId: group.canonical_table_id,
    groupId: group.id,
  });

  return (
    <Text c="text-secondary" data-testid="tenant-group-note">
      {jt`This table is a shard segment of ${(
        <Anchor key="shard" component={ForwardRefLink} to={url}>
          {title}
        </Anchor>
      )}`}
    </Text>
  );
}
