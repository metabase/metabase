import { t } from "ttag";

import { SetByEnvVar } from "metabase/common/components/SetByEnvVar";
import { useAdminSetting } from "metabase/settings";
import { Stack } from "metabase/ui";

import { LlmModelSelect } from "./LlmModelSelect";

export type LlmModelSettingKey = "llm-metabot-provider" | "llm-mini-model";

export function LlmModelPicker({
  settingKey = "llm-metabot-provider",
  label = t`Model`,
  description = t`Metabot uses this model by default. Models are listed per connected provider.`,
}: {
  settingKey?: LlmModelSettingKey;
  label?: string;
  description?: string;
}) {
  const {
    value: modelRef,
    updateSetting,
    settingDetails,
  } = useAdminSetting(settingKey);

  const isEnvSetting = !!settingDetails?.is_env_setting;
  const envVarName = isEnvSetting ? settingDetails?.env_name : undefined;

  const handleChange = async (value: string | null) => {
    if (!value) {
      return;
    }
    await updateSetting({ key: settingKey, value });
  };

  return (
    <Stack gap="sm">
      <LlmModelSelect
        label={label}
        description={description}
        value={modelRef ?? null}
        onChange={handleChange}
        disabled={isEnvSetting}
      />
      {envVarName && <SetByEnvVar varName={envVarName} />}
    </Stack>
  );
}
