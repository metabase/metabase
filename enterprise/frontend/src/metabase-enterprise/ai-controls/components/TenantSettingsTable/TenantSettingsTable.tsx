import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import {
  AdminDataTable,
  type AdminDataTableColumn,
} from "metabase/admin/components/AdminDataTable";
import { SearchFilter } from "metabase/admin/people/components/SearchFilter";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { Stack } from "metabase/ui";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";
import {
  useGetAIControlsTenantSettingsQuery,
  useListTenantsQuery,
} from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

const PAGE_SIZE = 25;

type TenantSettingsColumn = Pick<
  AdminDataTableColumn<Tenant>,
  "key" | "title" | "headerProps"
> & {
  render: (
    tenant: Tenant,
    settings: MetabotTenantSettings | undefined,
  ) => ReactNode;
};

type TenantSettingsTableProps = {
  /** The columns after the Tenant column. */
  columns: TenantSettingsColumn[];
  searchText: string;
  onSearchTextChange: (searchText: string) => void;
  /** Current page, 0-indexed. */
  page: number;
  onPageChange: (page: number) => void;
  onRowClick?: (tenant: Tenant) => void;
};

/** The active tenants with their AI settings, a search and pages. */
export function TenantSettingsTable({
  columns,
  searchText,
  onSearchTextChange,
  page,
  onPageChange,
  onRowClick,
}: TenantSettingsTableProps) {
  const query = useDebouncedValue(searchText.trim(), SEARCH_DEBOUNCE_DURATION);

  const {
    data: tenants,
    isFetching: isFetchingTenants,
    error: tenantsError,
  } = useListTenantsQuery({
    status: "active",
    query: query || undefined,
    limit: PAGE_SIZE,
    offset: page * PAGE_SIZE,
  });
  const {
    data: tenantSettings,
    isLoading: isLoadingTenantSettings,
    error: tenantSettingsError,
  } = useGetAIControlsTenantSettingsQuery();

  const tableColumns = useMemo((): AdminDataTableColumn<Tenant>[] => {
    const settingsByTenantId = new Map(
      tenantSettings?.map((settings) => [settings.tenant_id, settings]),
    );
    return [
      { key: "tenant", title: t`Tenant`, render: (tenant) => tenant.name },
      ...columns.map(({ render, ...column }) => ({
        ...column,
        render: (tenant: Tenant) =>
          render(tenant, settingsByTenantId.get(tenant.id)),
      })),
    ];
  }, [columns, tenantSettings]);

  return (
    <Stack gap="lg">
      <SearchFilter
        value={searchText}
        onChange={onSearchTextChange}
        placeholder={t`Search tenants`}
      />
      <AdminDataTable
        columns={tableColumns}
        rows={tenantSettings ? (tenants?.data ?? []) : []}
        getRowKey={(tenant) => tenant.id}
        loading={isFetchingTenants || isLoadingTenantSettings}
        error={tenantsError ?? tenantSettingsError}
        emptyText={t`No tenants found`}
        onRowClick={onRowClick}
        pagination={{
          page,
          pageSize: PAGE_SIZE,
          total: tenants?.total ?? 0,
          onPageChange,
          showTotal: true,
        }}
      />
    </Stack>
  );
}
