import type { ReactNode } from "react";
import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { Icon, Stack } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { getRequiredFilterMessage } from "../../utils";

type RequiredFilterEmptyStateProps = {
  query: Lib.Query;
  violation: Lib.RequiredFilterViolation;
  /** Overrides the default "no default value" message when shown for another reason (e.g. an earlier notebook step preview). */
  message?: string;
  action?: ReactNode;
};

/** Shown in place of data when a Table's required filter prevents sending a query. */
export function RequiredFilterEmptyState({
  query,
  violation,
  message,
  action,
}: RequiredFilterEmptyStateProps) {
  return (
    <Stack h="100%" justify="center" align="center" gap="md" p="lg">
      <EmptyState
        illustrationElement={
          <Icon name="filter" size={32} c="text-secondary" />
        }
        spacing="sm"
        title={t`This table needs a filter`}
        message={message ?? getRequiredFilterMessage(query, violation)}
      />
      {action}
    </Stack>
  );
}
