import { useCallback } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useMetadataToasts } from "metabase/common/hooks";
import { useBlurSavedInput } from "metabase-enterprise/ai-controls/hooks";
import { PromptEditor } from "metabase-enterprise/ai-controls/pages/MetabotSystemPromptsPage/PromptEditor";
import { useUpdateAIControlsTenantSettingsMutation } from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

type TenantPromptEditorProps = {
  tenant: Tenant;
  settings: MetabotTenantSettings | undefined;
  column: "chat_system_prompt" | "nlq_system_prompt" | "sql_system_prompt";
  label: string;
};

/** Loads its text only once, so it needs the settings from the start, and a `key` per tenant. */
export function TenantPromptEditor({
  tenant,
  settings,
  column,
  label,
}: TenantPromptEditorProps) {
  const [updateSettings] = useUpdateAIControlsTenantSettingsMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();

  const handleSave = useCallback(
    async (text: string) => {
      try {
        await updateSettings({
          tenant_id: tenant.id,
          [column]: text || null,
        }).unwrap();
        sendSuccessToast(t`Changes saved`);
      } catch (error) {
        sendErrorToast(
          getErrorMessage(
            error,
            t`Couldn't save the instructions of ${tenant.name}`,
          ),
        );
      }
    },
    [updateSettings, tenant, column, sendSuccessToast, sendErrorToast],
  );

  const { inputValue, handleInputChange, handleBlur } = useBlurSavedInput({
    value: settings?.[column] ?? null,
    isLoading: false,
    onSave: handleSave,
  });

  return (
    <PromptEditor
      label={label}
      value={inputValue ?? ""}
      onChange={handleInputChange}
      onBlur={handleBlur}
    />
  );
}
