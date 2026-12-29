import { t } from "ttag";

import { useUrlState } from "metabase/common/hooks/use-url-state";
import { Navigate, useLocation } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Tabs, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useHasTenantSettings } from "metabase-enterprise/ai-controls/hooks";

import { DESIGNS } from "./designs";
import { urlStateConfig } from "./url-state";

export function MetabotToolsAccessPage() {
  const hasTenantSettings = useHasTenantSettings();

  if (!hasTenantSettings) {
    return <Navigate to={Urls.adminAiSettings()} replace />;
  }
  return <ToolsAccessTabs />;
}

function ToolsAccessTabs() {
  const [urlState, { patchUrlState }] = useUrlState(
    useLocation(),
    urlStateConfig,
  );
  const { tab, design } = urlState;
  const Design = Object.hasOwn(DESIGNS, design)
    ? DESIGNS[design]
    : Object.values(DESIGNS)[0];

  return (
    <SettingsPageWrapper
      title={t`Metabot tools access`}
      description={t`Choose which tools Metabot can use for the users of a tenant. People still need their usual permissions. Without search or read_resource, Metabot often can't find data.`}
    >
      <Tabs
        value={tab}
        onChange={(value) =>
          value && patchUrlState({ tab: value }, { immediate: true })
        }
      >
        <Tabs.List mb="lg">
          <Tabs.Tab value="user-groups">{t`User groups`}</Tabs.Tab>
          <Tabs.Tab value="tenant-groups">{t`Tenant groups`}</Tabs.Tab>
          <Tabs.Tab value="specific-tenants">{t`Specific tenants`}</Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="user-groups">
          <Text>{t`Tool access by user group is not available yet. Nothing here limits Metabot's tools.`}</Text>
        </Tabs.Panel>

        <Tabs.Panel value="tenant-groups">
          <Text>{t`Tool access by tenant group is not available yet. Nothing here limits Metabot's tools.`}</Text>
        </Tabs.Panel>

        <Tabs.Panel value="specific-tenants">
          <Design urlState={urlState} patchUrlState={patchUrlState} />
        </Tabs.Panel>
      </Tabs>
    </SettingsPageWrapper>
  );
}
