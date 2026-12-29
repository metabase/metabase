import { useCallback } from "react";

import { useAdminSetting } from "metabase/settings";
import type {
  EnterpriseSettingKey,
  EnterpriseSettings,
} from "metabase-types/api";

import { useBlurSavedInput } from "./useBlurSavedInput";

type StringSettingKey = {
  [K in EnterpriseSettingKey]: EnterpriseSettings[K] extends
    | string
    | null
    | undefined
    ? K
    : never;
}[EnterpriseSettingKey];

/**
 * Persists a text setting on blur and on unmount. Suited for settings whose
 * saves shouldn't be debounced (e.g. Metabot system prompts).
 */
export function useAdminSettingWithBlurInput(settingName: StringSettingKey) {
  const { value, isLoading, updateSetting } = useAdminSetting(settingName);

  return useBlurSavedInput({
    value,
    isLoading,
    onSave: useCallback(
      (newValue: string) => {
        updateSetting({ key: settingName, value: newValue });
      },
      [settingName, updateSetting],
    ),
  });
}
