import { useMemo } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useMetadataToasts } from "metabase/common/hooks";
import {
  useGetAIControlsTenantSettingsQuery,
  useGetAIControlsTenantToolsQuery,
  useUpdateAIControlsTenantSettingsMutation,
} from "metabase-enterprise/api";
import type { MetabotToolInfo, Tenant } from "metabase-types/api";

type UseTenantToolsResult = {
  /** Every tool that an admin can disable, or undefined while loading. */
  tools: MetabotToolInfo[] | undefined;
  /** The names of the disabled tools in `tools`. While saving, the names being saved. */
  disabledTools: string[];
  /** Saves the whole list at once. A failure shows a toast. */
  setDisabledTools: (toolNames: string[]) => Promise<void>;
  isSaving: boolean;
  isLoading: boolean;
  error: unknown;
};

/** The Metabot tools of a tenant. The only place where the page loads and saves them. */
export function useTenantTools(tenant: Tenant): UseTenantToolsResult {
  const {
    data: tools,
    isLoading: isLoadingTools,
    error: toolsError,
  } = useGetAIControlsTenantToolsQuery();
  const {
    data: tenantSettings,
    isLoading: isLoadingSettings,
    error: settingsError,
  } = useGetAIControlsTenantSettingsQuery();
  const [updateSettings, { isLoading: isSaving, originalArgs }] =
    useUpdateAIControlsTenantSettingsMutation();
  const { sendErrorToast } = useMetadataToasts();

  const knownNames = useMemo(
    () => new Set(tools?.map(({ name }) => name)),
    [tools],
  );
  const storedNames =
    tenantSettings?.find(({ tenant_id }) => tenant_id === tenant.id)
      ?.disabled_tools ?? [];
  const currentNames = isSaving
    ? (originalArgs?.disabled_tools ?? [])
    : storedNames;

  const setDisabledTools = async (toolNames: string[]) => {
    // Names of tools that Metabot no longer has. Only the admin's own changes may alter the list.
    const oldNames = storedNames.filter((name) => !knownNames.has(name));
    try {
      await updateSettings({
        tenant_id: tenant.id,
        disabled_tools: [...oldNames, ...toolNames],
      }).unwrap();
    } catch (error) {
      sendErrorToast(
        getErrorMessage(error, t`Couldn't save the tools of ${tenant.name}`),
      );
    }
  };

  return {
    tools,
    disabledTools: currentNames.filter((name) => knownNames.has(name)),
    setDisabledTools,
    isSaving,
    isLoading: isLoadingTools || isLoadingSettings,
    error: toolsError ?? settingsError,
  };
}
