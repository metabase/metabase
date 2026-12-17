import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { Icon, Stack } from "metabase/ui";
import * as Lib from "metabase-lib";

type RequiredFilterEmptyStateProps = {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
};

/** Shown in place of data when a Table's required filter has no default value, so no query was sent. */
export function RequiredFilterEmptyState({
  query,
  violation,
}: RequiredFilterEmptyStateProps) {
  return (
    <Stack h="100%" justify="center" align="center" p="lg">
      <EmptyState
        illustrationElement={
          <Icon name="filter" size={32} c="text-secondary" />
        }
        spacing="sm"
        title={t`This table needs a filter`}
        message={getRequiredFilterMessage(query, violation)}
      />
    </Stack>
  );
}

/** Names the Table and the field of a required filter that has no default value. */
export function getRequiredFilterMessage(
  query: Lib.Query,
  violation: Lib.RequiredFilterViolation,
): string {
  const tableName = Lib.displayInfo(query, 0, violation.table).displayName;
  const fieldName = Lib.displayInfo(query, 0, violation.column).displayName;
  return t`Queries on ${tableName} need a filter on ${fieldName}, and it has no default value.`;
}
