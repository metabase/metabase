import { useMemo } from "react";
import { t } from "ttag";

import {
  AdminDataTable,
  type AdminDataTableColumn,
} from "metabase/admin/components/AdminDataTable";
import { SearchFilter } from "metabase/admin/people/components/SearchFilter";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useUrlState } from "metabase/common/hooks/use-url-state";
import { Navigate, useLocation, useNavigate } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";
import { useHasTenantSettings } from "metabase-enterprise/ai-controls/hooks";
import {
  useGetAIControlsTenantSettingsQuery,
  useListTenantsQuery,
} from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

import { urlStateConfig } from "./url-state";
import { tenantUrl } from "./urls";

const PAGE_SIZE = 25;

export function TenantsPage() {
  const hasTenantSettings = useHasTenantSettings();

  if (!hasTenantSettings) {
    return <Navigate to={Urls.adminAiSettings()} replace />;
  }
  return (
    <SettingsPageWrapper
      title={t`Tenants`}
      description={t`Open a tenant to change its models, prompt instructions and tools.`}
    >
      <TenantList />
    </SettingsPageWrapper>
  );
}

function TenantList() {
  const navigate = useNavigate();
  const [{ query, page }, { patchUrlState, searchString }] = useUrlState(
    useLocation(),
    urlStateConfig,
  );
  const debouncedQuery = useDebouncedValue(
    query.trim(),
    SEARCH_DEBOUNCE_DURATION,
  );

  const {
    data: tenants,
    isFetching: isFetchingTenants,
    error: tenantsError,
  } = useListTenantsQuery({
    status: "active",
    query: debouncedQuery || undefined,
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
        key: "own-settings",
        title: t`Own settings`,
        render: (tenant) =>
          getOwnSettingNames(settingsByTenantId.get(tenant.id)).join(", ") ||
          t`None`,
      },
    ];
  }, [tenantSettings]);

  return (
    <Stack gap="lg">
      <SearchFilter
        value={query}
        onChange={(value) => patchUrlState({ query: value, page: 0 })}
        placeholder={t`Search tenants`}
      />
      <AdminDataTable
        columns={columns}
        rows={tenantSettings ? (tenants?.data ?? []) : []}
        getRowKey={(tenant) => tenant.id}
        loading={isFetchingTenants || isLoadingTenantSettings}
        error={tenantsError ?? tenantSettingsError}
        emptyText={t`No tenants found`}
        onRowClick={(tenant) => navigate(tenantUrl(tenant.id, searchString))}
        pagination={{
          page,
          pageSize: PAGE_SIZE,
          total: tenants?.total ?? 0,
          onPageChange: (value) =>
            patchUrlState({ page: value }, { immediate: true }),
          showTotal: true,
        }}
      />
    </Stack>
  );
}

/** The cards on the page of a tenant that have a value. A tenant without any can still have a row of nulls. */
function getOwnSettingNames(
  settings: MetabotTenantSettings | undefined,
): string[] {
  if (!settings) {
    return [];
  }
  const hasModels = settings.default_model || settings.mini_model;
  const hasPrompts =
    settings.chat_system_prompt ||
    settings.nlq_system_prompt ||
    settings.sql_system_prompt;
  const hasTools = settings.disabled_tools?.length;

  return [
    ...(hasModels ? [t`Models`] : []),
    ...(hasPrompts ? [t`System prompts`] : []),
    ...(hasTools ? [t`Tools`] : []),
  ];
}
