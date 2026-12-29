import { useState } from "react";
import { t } from "ttag";

import { Navigate } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Tabs, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useHasTenantSettings } from "metabase-enterprise/ai-controls/hooks";

type ToolsAccessTab = "user-groups" | "tenant-groups" | "specific-tenants";

export function MetabotToolsAccessPage() {
  const hasTenantSettings = useHasTenantSettings();

  if (!hasTenantSettings) {
    return <Navigate to={Urls.adminAiSettings()} replace />;
  }
  return <ToolsAccessTabs />;
}

function ToolsAccessTabs() {
  const [tab, setTab] = useState<ToolsAccessTab>("specific-tenants");

  return (
    <SettingsPageWrapper
      title={t`Metabot tools access`}
      description={t`Choose which tools Metabot can use for the users of a tenant. People still need their usual permissions. Without search or read_resource, Metabot often can't find data.`}
    >
      <Tabs value={tab} onChange={(value) => value && setTab(value)}>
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

        <Tabs.Panel value="specific-tenants">{null}</Tabs.Panel>
      </Tabs>
    </SettingsPageWrapper>
  );
}
