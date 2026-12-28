import { useMemo } from "react";
import { t } from "ttag";

import { Ellipsified } from "metabase/ui";
import { TenantSettingsTable } from "metabase-enterprise/ai-controls/components/TenantSettingsTable";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

import S from "./TenantPromptsTab.module.css";
import type { TenantPromptColumn } from "./types";

type TenantPromptsTabProps = {
  column: TenantPromptColumn;
  searchText: string;
  onSearchTextChange: (searchText: string) => void;
  page: number;
  onPageChange: (page: number) => void;
  onRowClick: (tenant: Tenant) => void;
};

export function TenantPromptsTab({
  column,
  ...tableProps
}: TenantPromptsTabProps) {
  const columns = useMemo(
    () => [
      {
        key: column,
        title: t`Instructions`,
        headerProps: { className: S.instructionsHeader },
        render: (
          _tenant: Tenant,
          settings: MetabotTenantSettings | undefined,
        ) => (
          // no tooltip: it would hold the whole text, which can be pages long
          <Ellipsified className={S.instructions} showTooltip={false}>
            {settings?.[column] ?? t`None`}
          </Ellipsified>
        ),
      },
    ],
    [column],
  );

  return <TenantSettingsTable columns={columns} {...tableProps} />;
}
