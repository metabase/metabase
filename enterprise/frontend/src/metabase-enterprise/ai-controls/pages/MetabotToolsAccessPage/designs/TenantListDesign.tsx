import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Anchor, Ellipsified, Group, Icon, Stack, Title } from "metabase/ui";
import { TenantSettingsTable } from "metabase-enterprise/ai-controls/components/TenantSettingsTable";
import { useGetTenantQuery } from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

import { TenantToolsTable } from "../shared/TenantToolsTable";

import S from "./TenantListDesign.module.css";
import type { DesignProps } from "./types";

/** A list of the tenants, and a view with the tools of the one that is open. */
export function TenantListDesign({ urlState, patchUrlState }: DesignProps) {
  const { tenant: tenantId, query, page } = urlState;

  if (tenantId !== null) {
    return (
      <TenantTools
        tenantId={tenantId}
        onBack={() => patchUrlState({ tenant: null }, { immediate: true })}
      />
    );
  }
  return (
    <TenantSettingsTable
      columns={[
        {
          key: "disabled_tools",
          title: t`Disabled tools`,
          headerProps: { className: S.disabledToolsHeader },
          render: (_tenant, settings) => <DisabledTools settings={settings} />,
        },
      ]}
      searchText={query}
      onSearchTextChange={(value) => patchUrlState({ query: value, page: 0 })}
      page={page}
      onPageChange={(value) =>
        patchUrlState({ page: value }, { immediate: true })
      }
      onRowClick={(tenant) =>
        patchUrlState({ tenant: tenant.id }, { immediate: true })
      }
    />
  );
}

type DisabledToolsProps = { settings: MetabotTenantSettings | undefined };

function DisabledTools({ settings }: DisabledToolsProps) {
  return (
    <Ellipsified className={S.disabledTools}>
      {settings?.disabled_tools?.join(", ") ?? t`None`}
    </Ellipsified>
  );
}

type TenantToolsProps = {
  tenantId: Tenant["id"];
  onBack: () => void;
};

function TenantTools({ tenantId, onBack }: TenantToolsProps) {
  // `currentData`, because `data` is the previous tenant while the next one loads
  const { currentData: tenant, error } = useGetTenantQuery(tenantId);

  return (
    <Stack gap="md">
      <Anchor
        component="button"
        type="button"
        c="text-secondary"
        size="sm"
        onClick={onBack}
        style={{ alignSelf: "flex-start" }}
      >
        <Group component="span" gap="xxs">
          <Icon name="chevronleft" size={12} />
          <span>{t`Specific tenants`}</span>
        </Group>
      </Anchor>
      {tenant ? (
        <>
          <Title order={2}>{tenant.name}</Title>
          <TenantToolsTable key={tenant.id} tenant={tenant} />
        </>
      ) : (
        <LoadingAndErrorWrapper loading={error == null} error={error} />
      )}
    </Stack>
  );
}
