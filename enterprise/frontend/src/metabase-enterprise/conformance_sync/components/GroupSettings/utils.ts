import { t } from "ttag";

import type {
  ConformanceCloseRule,
  ConformanceCloseRuleMode,
  ConformanceGroupDetails,
  ConformanceOrderedParameter,
} from "metabase-types/api";

import { getPartitionCountLabel, getShardCountLabel } from "../../utils";

const DEFAULT_CLOSE_RULES: Record<
  ConformanceOrderedParameter,
  ConformanceCloseRule
> = {
  DATE: { mode: "LOOKBACK", value: 7 },
  YYYY_MM: { mode: "LOOKBACK", value: 3 },
  NUM: { mode: "LAST_N", value: 3 },
};

/** The rule that checking "Close partitions?" saves. */
export function getDefaultCloseRule(
  orderedParameter: ConformanceOrderedParameter,
): ConformanceCloseRule {
  return DEFAULT_CLOSE_RULES[orderedParameter];
}

export function getCloseRuleModeOptions(
  orderedParameter: ConformanceOrderedParameter,
): { value: ConformanceCloseRuleMode; label: string }[] {
  const newestOption = {
    value: "LAST_N" as const,
    label: t`Newest partitions`,
  };
  const lookbackOption = {
    value: "LOOKBACK" as const,
    label: t`Look-back window`,
  };
  // a number in the name has no date to look back from
  return orderedParameter === "NUM"
    ? [newestOption]
    : [newestOption, lookbackOption];
}

export function isCloseRuleMode(
  value: string | null,
): value is ConformanceCloseRuleMode {
  return value === "LAST_N" || value === "LOOKBACK";
}

/** The label of the number input: what the number counts. */
export function getCloseRuleUnitLabel(
  mode: ConformanceCloseRuleMode,
  orderedParameter: ConformanceOrderedParameter,
): string {
  if (mode === "LAST_N") {
    return t`Partitions`;
  }
  return orderedParameter === "YYYY_MM" ? t`Months` : t`Days`;
}

/**
 * "30 partitions in analytics" for a partitioned table, "8 shards" for a table in a sharded schema, and
 * "40 partitions in 8 shards" for a partitioned table across schemas.
 */
export function getStandsForLabel(group: ConformanceGroupDetails): string {
  if (isShardGroup(group)) {
    return getShardCountLabel(group.member_count);
  }

  const partitionCountLabel = getPartitionCountLabel(group.member_count);
  if (group.schema != null) {
    return t`${partitionCountLabel} in ${group.schema}`;
  }

  const schemaCount = new Set(group.tables.map((table) => table.schema)).size;
  return t`${partitionCountLabel} in ${getShardCountLabel(schemaCount)}`;
}

/** A SHARD group, or a group across schemas without an axis. */
export function isShardGroup(
  group: Pick<ConformanceGroupDetails, "axis" | "schema">,
): boolean {
  return group.axis === "SHARD" || (group.axis == null && group.schema == null);
}

export function getGroupTitle(
  group: Pick<ConformanceGroupDetails, "axis" | "schema">,
): string {
  return isShardGroup(group)
    ? t`Table in a sharded schema`
    : t`Partitioned table`;
}

/** The "Sample partition" or "Sample shard" row: the sample table name, or for a shard its schema. */
export function getSampleRow(
  group: ConformanceGroupDetails,
): { label: string; value: string } | undefined {
  const sampleTable = group.tables.find(
    (table) => table.id === group.canonical_table_id,
  );
  if (sampleTable == null) {
    return undefined;
  }
  return isShardGroup(group)
    ? {
        label: t`Sample shard`,
        value: group.canonical_schema ?? sampleTable.schema,
      }
    : { label: t`Sample partition`, value: sampleTable.name };
}

export function isPositiveInteger(value: unknown): value is number {
  return typeof value === "number" && Number.isInteger(value) && value > 0;
}
