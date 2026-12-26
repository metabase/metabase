import { useMemo } from "react";
import { t } from "ttag";

import { useUrlState } from "metabase/common/hooks/use-url-state";
import { useLocation } from "metabase/router";
import { useSetting } from "metabase/settings";
import { AiAnalyticsSectionLayout } from "metabase-enterprise/monitor/ai-auditing/components/AiAnalyticsSectionLayout";
import { NewQuestionButton } from "metabase-enterprise/monitor/ai-auditing/components/NewQuestionButton";
import {
  DATA_APP_LOG_VIEW,
  buildDataAppLogCountQuery,
  getMissingDataAppLogColumns,
  scopeToDataApps,
} from "metabase-enterprise/monitor/ai-auditing/data-apps-analytics/query-utils";
import { dataAppsAnalyticsUrlStateConfig } from "metabase-enterprise/monitor/ai-auditing/data-apps-analytics/url-state";
import {
  MonitorFilters,
  useFilterOptions,
} from "metabase-enterprise/monitor/components/MonitorFilters";
import { VIEW_GROUP_MEMBERS } from "metabase-enterprise/monitor/constants";
import { useAuditTable } from "metabase-enterprise/monitor/hooks/useAuditTable";
import { useHasData } from "metabase-enterprise/monitor/hooks/useHasData";

import { DataAppFilterSelect } from "./DataAppFilterSelect";
import { DataAppLogTable } from "./DataAppLogTable";
import { EntityTypeFilterSelect } from "./EntityTypeFilterSelect";

// Narrower than the other Monitor pages' filters, so this page's six fit in one row.
const FILTER_WIDTH = 160;

export function DataAppsAnalyticsPage() {
  const location = useLocation();
  const [
    { date, user, group, tenant, app, type, page, sort_column, sort_direction },
    { patchUrlState },
  ] = useUrlState(location, dataAppsAnalyticsUrlStateConfig);

  const {
    dateFilter,
    userId,
    groupId,
    tenantId,
    groupNoFilterValue,
    userOptions,
    groupOptions,
    tenantOptions,
    hasTenants,
  } = useFilterOptions({ date, user, group, tenant });

  const hasPii = useSetting("analytics-pii-retention-enabled") === true;
  const audit = useAuditTable(DATA_APP_LOG_VIEW);
  const groupMembersAudit = useAuditTable(VIEW_GROUP_MEMBERS);
  const groupMembersTable = groupMembersAudit.table;
  const missingColumns = useMemo(
    () =>
      audit.provider && audit.table
        ? getMissingDataAppLogColumns({
            provider: audit.provider,
            table: audit.table,
          })
        : [],
    [audit.provider, audit.table],
  );
  // Without these columns the page can't scope the log to data apps, so it queries nothing.
  const hasFilterColumns = missingColumns.length === 0;
  const provider = hasFilterColumns ? audit.provider : null;
  const table = hasFilterColumns ? audit.table : null;
  const missingColumnsError = hasFilterColumns
    ? undefined
    : t`The query log is missing the columns this page filters on: ${missingColumns.join(", ")}.`;

  const filters = useMemo(
    () => ({
      dateFilter,
      userId,
      groupId,
      tenantId,
      dataAppName: app ?? undefined,
      entityType: type ?? undefined,
    }),
    [app, dateFilter, groupId, tenantId, type, userId],
  );
  const sortingOptions = useMemo(
    () => ({ sort_column, sort_direction }),
    [sort_column, sort_direction],
  );

  const countQuery = useMemo(
    () =>
      provider && table && groupMembersTable
        ? buildDataAppLogCountQuery({
            provider,
            table,
            groupMembersTable,
            ...filters,
          })
        : null,
    [provider, table, groupMembersTable, filters],
  );
  const { isInitialLoading, count, error } = useHasData(countQuery);

  return (
    <AiAnalyticsSectionLayout
      title={t`Data app analytics`}
      filtersAction={
        hasFilterColumns && (
          <NewQuestionButton
            viewName={DATA_APP_LOG_VIEW}
            scopeQuery={scopeToDataApps}
          />
        )
      }
      filters={
        <MonitorFilters
          date={date}
          onDateChange={(val) => patchUrlState({ date: val, page: 0 })}
          userFilter={{
            value: user,
            options: userOptions,
            onChange: (val) => patchUrlState({ user: val, page: 0 }),
          }}
          groupFilter={{
            value: group,
            options: groupOptions,
            noFilterValue: groupNoFilterValue,
            onChange: (val) => patchUrlState({ group: val, page: 0 }),
          }}
          tenantFilter={
            hasTenants
              ? {
                  value: tenant,
                  options: tenantOptions,
                  onChange: (val) => patchUrlState({ tenant: val, page: 0 }),
                }
              : undefined
          }
          leadingFilter={
            <>
              <DataAppFilterSelect
                value={app}
                onChange={(val) => patchUrlState({ app: val, page: 0 })}
                provider={provider}
                table={table}
                dateFilter={dateFilter}
                width={FILTER_WIDTH}
              />
              <EntityTypeFilterSelect
                value={type}
                onChange={(val) => patchUrlState({ type: val, page: 0 })}
                width={FILTER_WIDTH}
              />
            </>
          }
          filterWidth={FILTER_WIDTH}
        />
      }
      error={
        error ?? audit.error ?? groupMembersAudit.error ?? missingColumnsError
      }
      isInitialLoading={isInitialLoading}
      isTableRoute
    >
      <DataAppLogTable
        provider={provider}
        table={table}
        groupMembersTable={groupMembersTable}
        filters={filters}
        hasPii={hasPii}
        hasTenants={hasTenants}
        page={page}
        total={count}
        onPageChange={(newPage) =>
          patchUrlState({ page: newPage }, { immediate: true })
        }
        sortingOptions={sortingOptions}
        onSortingOptionsChange={(newSorting) =>
          patchUrlState({
            sort_column: newSorting.sort_column,
            sort_direction: newSorting.sort_direction,
            page: 0,
          })
        }
      />
    </AiAnalyticsSectionLayout>
  );
}
