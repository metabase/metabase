import { useCallback } from "react";
import { c, t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useMetadataToasts } from "metabase/common/hooks";
import { Navigate, useLocation, useParams } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Group, Icon, Stack, Text } from "metabase/ui";
import { useBlurSavedInput } from "metabase-enterprise/ai-controls/hooks";
import {
  PATHS,
  adminAiPath,
  tenantPromptListPath,
} from "metabase-enterprise/ai-controls/paths";
import {
  useGetAIControlsTenantSettingsQuery,
  useGetTenantQuery,
  useUpdateAIControlsTenantSettingsMutation,
} from "metabase-enterprise/api";
import type { Tenant } from "metabase-types/api";

import PageS from "./MetabotSystemPromptsPage.module.css";
import { PromptEditor } from "./PromptEditor";
import S from "./TenantPromptPage.module.css";
import type { TenantPromptColumn } from "./types";
import { useHasTenantPrompts } from "./useHasTenantPrompts";

type TenantPromptPageProps = {
  /** The path of the system prompt page that lists the tenants. */
  promptPath: string;
  column: TenantPromptColumn;
  getEditorLabel: (tenantName: string) => string;
};

function TenantPromptPage(props: TenantPromptPageProps) {
  const hasTenantPrompts = useHasTenantPrompts();

  if (!hasTenantPrompts) {
    return <Navigate to={props.promptPath} replace />;
  }
  return <TenantPrompt {...props} />;
}

function TenantPrompt({
  promptPath,
  column,
  getEditorLabel,
}: TenantPromptPageProps) {
  const { search } = useLocation();
  const { tenantId } = useParams<{ tenantId: string }>();
  // `currentData`, because `data` is the previous tenant while the next one loads
  const { currentData: tenant, error: tenantError } = useGetTenantQuery(
    Number(tenantId),
  );
  const { data: tenantSettings, error: tenantSettingsError } =
    useGetAIControlsTenantSettingsQuery();
  const error = tenantError ?? tenantSettingsError;

  return (
    <Stack gap="md" className={PageS.wrapper}>
      <Link
        to={tenantPromptListPath(promptPath, search)}
        className={S.backLink}
      >
        <Group gap="xxs">
          <Icon name="chevronleft" size={12} />
          <Text size="sm" c="text-secondary">{t`Specific tenants`}</Text>
        </Group>
      </Link>
      {/* A failed refetch keeps the data, and so the editor with its unsaved text. */}
      {tenant && tenantSettings ? (
        <SettingsPageWrapper title={tenant.name} className={S.content}>
          <TenantPromptEditor
            // the editor loads its text only once
            key={tenant.id}
            tenant={tenant}
            column={column}
            savedText={
              tenantSettings.find(({ tenant_id }) => tenant_id === tenant.id)?.[
                column
              ] ?? null
            }
            label={getEditorLabel(tenant.name)}
          />
        </SettingsPageWrapper>
      ) : (
        <LoadingAndErrorWrapper loading={error == null} error={error} />
      )}
    </Stack>
  );
}

type TenantPromptEditorProps = {
  tenant: Tenant;
  column: TenantPromptColumn;
  savedText: string | null;
  label: string;
};

function TenantPromptEditor({
  tenant,
  column,
  savedText,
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
    value: savedText,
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

export function TenantChatPromptPage() {
  return (
    <TenantPromptPage
      promptPath={adminAiPath(PATHS.chatPrompt)}
      column="chat_system_prompt"
      getEditorLabel={(tenantName) =>
        c("{0} is the name of a tenant")
          .t`AI chat prompt instructions for ${tenantName}`
      }
    />
  );
}

export function TenantNaturalLanguagePromptPage() {
  return (
    <TenantPromptPage
      promptPath={adminAiPath(PATHS.naturalLanguagePrompt)}
      column="nlq_system_prompt"
      getEditorLabel={(tenantName) =>
        c("{0} is the name of a tenant")
          .t`Natural language query prompt instructions for ${tenantName}`
      }
    />
  );
}

export function TenantSqlGenerationPromptPage() {
  return (
    <TenantPromptPage
      promptPath={adminAiPath(PATHS.sqlGenerationPrompt)}
      column="sql_system_prompt"
      getEditorLabel={(tenantName) =>
        c("{0} is the name of a tenant")
          .t`SQL generation prompt instructions for ${tenantName}`
      }
    />
  );
}
