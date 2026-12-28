import { useMemo, useState } from "react";
import { t } from "ttag";

import { usePagination } from "metabase/common/hooks/use-pagination";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

import { TenantSettingsTable } from "../TenantSettingsTable";

import { TenantModelCell } from "./TenantModelCell";

export function TenantModelsTab() {
  const [searchText, setSearchText] = useState("");
  const { page, setPage, resetPage } = usePagination();

  const columns = useMemo(
    () => [
      {
        key: "default_model",
        title: t`Default model`,
        render: (
          tenant: Tenant,
          settings: MetabotTenantSettings | undefined,
        ) => (
          <TenantModelCell
            tenant={tenant}
            settings={settings}
            column="default_model"
          />
        ),
      },
      {
        key: "mini_model",
        title: t`Mini model`,
        render: (
          tenant: Tenant,
          settings: MetabotTenantSettings | undefined,
        ) => (
          <TenantModelCell
            tenant={tenant}
            settings={settings}
            column="mini_model"
          />
        ),
      },
    ],
    [],
  );

  const handleSearchTextChange = (value: string) => {
    setSearchText(value);
    resetPage();
  };

  return (
    <TenantSettingsTable
      columns={columns}
      searchText={searchText}
      onSearchTextChange={handleSearchTextChange}
      page={page}
      onPageChange={setPage}
    />
  );
}
