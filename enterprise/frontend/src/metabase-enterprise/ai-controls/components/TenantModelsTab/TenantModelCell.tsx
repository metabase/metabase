import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useMetadataToasts } from "metabase/common/hooks";
import { LlmModelSelect } from "metabase/metabot";
import { useLlmConnectionModels } from "metabase/metabot/hooks";
import { useSetting } from "metabase/settings";
import { useUpdateAIControlsTenantSettingsMutation } from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

type TenantModelCellProps = {
  tenant: Tenant;
  settings: MetabotTenantSettings | undefined;
  column: "default_model" | "mini_model";
};

export function TenantModelCell({
  tenant,
  settings,
  column,
}: TenantModelCellProps) {
  const internalModelRef = useSetting(
    column === "default_model" ? "llm-metabot-provider" : "llm-mini-model",
  );
  const { connections, modelNameByRef, isLoading } = useLlmConnectionModels();
  const { sendErrorToast } = useMetadataToasts();
  const [updateSettings, { isLoading: isSaving, originalArgs }] =
    useUpdateAIControlsTenantSettingsMutation();

  const storedModelRef = settings?.[column] ?? null;
  const modelRef = isSaving ? (originalArgs?.[column] ?? null) : storedModelRef;

  const isConnectionMissing =
    !isLoading &&
    modelRef != null &&
    !connections.some((connection) =>
      modelRef.startsWith(`${connection.key}/`),
    );

  const getPlaceholder = () => {
    if (column === "mini_model" && settings?.default_model != null) {
      return t`Automatic, same provider`;
    }
    const internalModelName = internalModelRef
      ? (modelNameByRef[internalModelRef] ?? internalModelRef)
      : "";
    return t`Internal: ${internalModelName}`;
  };

  const handleChange = async (value: string | null) => {
    try {
      await updateSettings({ tenant_id: tenant.id, [column]: value }).unwrap();
    } catch (error) {
      sendErrorToast(
        getErrorMessage(error, t`Couldn't save the model of ${tenant.name}`),
      );
    }
  };

  return (
    <LlmModelSelect
      aria-label={
        column === "default_model"
          ? t`Default model for ${tenant.name}`
          : t`Mini model for ${tenant.name}`
      }
      placeholder={getPlaceholder()}
      value={modelRef}
      onChange={handleChange}
      clearable
      disabled={isSaving}
      error={
        isConnectionMissing
          ? t`This model's connection no longer exists`
          : undefined
      }
      showUnlistedValue
    />
  );
}
