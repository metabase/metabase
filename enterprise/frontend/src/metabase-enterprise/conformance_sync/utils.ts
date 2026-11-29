import { msgid, ngettext, t } from "ttag";

import type {
  ConformanceSchemaGroupEntry,
  ConformanceTableGroupEntry,
  DatabaseConformanceGroupEntries,
} from "metabase/plugins";
import type {
  ConformanceGroup,
  ConformanceGroupId,
  ListDatabaseConformanceGroupsResponse,
  SchemaName,
} from "metabase-types/api";

/**
 * The tree entries of the groups of one database: a table entry for each PARTITION group in its schema, and a schema
 * entry for each set of schemas that hold the same SHARD groups. Groups without a sample table get no entry.
 * Each list is sorted by label.
 */
export function getGroupEntries({
  groups,
  schema_sets,
}: ListDatabaseConformanceGroupsResponse): DatabaseConformanceGroupEntries {
  const groupById = new Map(groups.map((group) => [group.id, group]));

  const tableGroupsBySchema = new Map<
    SchemaName,
    ConformanceTableGroupEntry[]
  >();
  groups
    .filter((group) => group.axis === "PARTITION")
    .forEach((group) => {
      const entry = getTableGroupEntry(group);
      const schemaName = group.schema ?? group.canonical_schema;
      if (entry == null || schemaName == null) {
        return;
      }
      tableGroupsBySchema.set(schemaName, [
        ...(tableGroupsBySchema.get(schemaName) ?? []),
        entry,
      ]);
    });

  const schemaGroups = schema_sets
    .map(
      (schemaSet): ConformanceSchemaGroupEntry => ({
        label: schemaSet.label,
        countLabel: getShardCountLabel(schemaSet.schemas.length),
        tableGroups: sortByLabel(
          getTableGroupEntries(schemaSet.group_ids, groupById),
        ),
      }),
    )
    .filter((schemaGroup) => schemaGroup.tableGroups.length > 0);

  return {
    schemaGroups: sortByLabel(schemaGroups),
    tableGroupsBySchema: new Map(
      [...tableGroupsBySchema].map(([schemaName, entries]) => [
        schemaName,
        sortByLabel(entries),
      ]),
    ),
  };
}

function getTableGroupEntries(
  groupIds: ConformanceGroupId[],
  groupById: Map<ConformanceGroupId, ConformanceGroup>,
): ConformanceTableGroupEntry[] {
  return groupIds.flatMap((groupId) => {
    const group = groupById.get(groupId);
    const entry = group != null ? getTableGroupEntry(group) : null;
    return entry != null ? [entry] : [];
  });
}

function getTableGroupEntry(
  group: ConformanceGroup,
): ConformanceTableGroupEntry | null {
  if (group.canonical_table_id == null || group.canonical_schema == null) {
    return null;
  }

  return {
    groupId: group.id,
    label: group.name_template,
    countLabel: getTableGroupCountLabel(group),
    canonicalTableId: group.canonical_table_id,
    canonicalSchemaName: group.canonical_schema,
  };
}

/** "30 partitions", "30 partitions · 9 open" for a group with a close rule, and "8 shards" for a SHARD group. */
function getTableGroupCountLabel({
  axis,
  member_count,
  close_rule,
  open_count,
}: ConformanceGroup): string {
  if (axis === "SHARD") {
    return getShardCountLabel(member_count);
  }
  const partitionCountLabel = getPartitionCountLabel(member_count);
  return close_rule != null
    ? t`${partitionCountLabel} · ${open_count} open`
    : partitionCountLabel;
}

export function getPartitionCountLabel(count: number): string {
  return ngettext(msgid`${count} partition`, `${count} partitions`, count);
}

export function getShardCountLabel(count: number): string {
  return ngettext(msgid`${count} shard`, `${count} shards`, count);
}

function sortByLabel<T extends { label: string }>(entries: readonly T[]): T[] {
  return [...entries].sort((a, b) => a.label.localeCompare(b.label));
}
