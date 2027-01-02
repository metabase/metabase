import { useMemo, useState } from "react";
import { t } from "ttag";

import {
  AdminDataTable,
  type AdminDataTableColumn,
} from "metabase/admin/components/AdminDataTable";
import { SearchFilter } from "metabase/admin/people/components/SearchFilter";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { usePagination } from "metabase/common/hooks/use-pagination";
import { Stack } from "metabase/ui";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";
import {
  useGetAIControlsTenantSettingsQuery,
  useListTenantsQuery,
} from "metabase-enterprise/api";
import type { Tenant } from "metabase-types/api";

import { TenantModelCell } from "./TenantModelCell";

const PAGE_SIZE = 25;

export function TenantModelsTab() {
  const [searchText, setSearchText] = useState("");
  const query = useDebouncedValue(searchText.trim(), SEARCH_DEBOUNCE_DURATION);
  const { page, setPage, resetPage } = usePagination();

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

  const columns = useMemo((): AdminDataTableColumn<Tenant>[] => {
    const settingsByTenantId = new Map(
      tenantSettings?.map((settings) => [settings.tenant_id, settings]),
    );
    return [
      { key: "tenant", title: t`Tenant`, render: (tenant) => tenant.name },
      {
        key: "default_model",
        title: t`Default model`,
        render: (tenant) => (
          <TenantModelCell
            tenant={tenant}
            settings={settingsByTenantId.get(tenant.id)}
            column="default_model"
          />
        ),
      },
      {
        key: "mini_model",
        title: t`Mini model`,
        render: (tenant) => (
          <TenantModelCell
            tenant={tenant}
            settings={settingsByTenantId.get(tenant.id)}
            column="mini_model"
          />
        ),
      },
    ];
  }, [tenantSettings]);

  const handleSearchChange = (value: string) => {
    setSearchText(value);
    resetPage();
  };

  return (
    <Stack gap="lg">
      <SearchFilter
        value={searchText}
        onChange={handleSearchChange}
        placeholder={t`Search tenants`}
      />
      <AdminDataTable
        columns={columns}
        rows={tenantSettings ? (tenants?.data ?? []) : []}
        getRowKey={(tenant) => tenant.id}
        loading={isFetchingTenants || isLoadingTenantSettings}
        error={tenantsError ?? tenantSettingsError}
        emptyText={t`No tenants found`}
        pagination={{
          page,
          pageSize: PAGE_SIZE,
          total: tenants?.total ?? 0,
          onPageChange: setPage,
          showTotal: true,
        }}
      />
    </Stack>
  );
}
