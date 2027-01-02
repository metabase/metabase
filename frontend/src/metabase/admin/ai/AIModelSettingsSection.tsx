import { useState } from "react";
import { t } from "ttag";

import { LlmModelPicker } from "metabase/metabot";
import { PLUGIN_AI_CONTROLS, PLUGIN_TENANTS } from "metabase/plugins";
import { useSetting } from "metabase/settings";
import {
  AdminSettingInput,
  SettingsSection,
} from "metabase/settings-components";
import { Stack, Tabs } from "metabase/ui";

type ModelsTabValue = "internal" | "specific-tenants";

export function AIModelSettingsSection({ id }: { id?: string }) {
  const isUsingTenants = useSetting("use-tenants");
  const [activeTab, setActiveTab] = useState<ModelsTabValue>("internal");

  const { TenantModelsTab } = PLUGIN_AI_CONTROLS;
  const hasTabs =
    TenantModelsTab != null && PLUGIN_TENANTS.isEnabled && isUsingTenants;

  return (
    <SettingsSection
      id={id}
      title={t`Models`}
      description={t`Pick which model each AI feature runs on. Models come from the providers you've connected.`}
    >
      {hasTabs ? (
        <Tabs
          value={activeTab}
          onChange={(value) => value && setActiveTab(value)}
        >
          <Tabs.List mb="lg">
            <Tabs.Tab value="internal">{t`Internal`}</Tabs.Tab>
            <Tabs.Tab value="specific-tenants">{t`Specific tenants`}</Tabs.Tab>
          </Tabs.List>

          <Tabs.Panel value="internal">
            <InternalModels />
          </Tabs.Panel>

          <Tabs.Panel value="specific-tenants">
            <TenantModelsTab />
          </Tabs.Panel>
        </Tabs>
      ) : (
        <InternalModels />
      )}
    </SettingsSection>
  );
}

function InternalModels() {
  const supportsFastMode = useSetting("llm-metabot-supports-fast-mode?");

  return (
    <Stack gap="xl">
      <LlmModelPicker
        settingKey="llm-metabot-provider"
        label={t`Default model`}
        description={t`Metabot, AI explorations and SQL generation all run on this model.`}
      />
      {supportsFastMode && (
        <AdminSettingInput
          name="llm-fast-mode"
          title={t`Fast mode`}
          description={t`Get faster responses from the default model at a higher price per token. On Anthropic, this requires an account enrolled in the fast mode research preview, and isn't available with a Priority Tier commitment.`}
          inputType="boolean"
        />
      )}
      <LlmModelPicker
        settingKey="llm-mini-model"
        label={t`Mini model`}
        description={t`Quick tasks, like naming conversations, run on this cheaper model. Defaults to the fastest model from the same provider as the default model.`}
      />
    </Stack>
  );
}
