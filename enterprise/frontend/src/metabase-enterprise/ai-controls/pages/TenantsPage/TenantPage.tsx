import type { ReactNode } from "react";
import { c, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Navigate, useLocation, useParams } from "metabase/router";
import {
  SettingsPageWrapper,
  SettingsSection,
} from "metabase/settings-components";
import { Flex, Group, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useHasTenantSettings } from "metabase-enterprise/ai-controls/hooks";
import {
  useGetAIControlsTenantSettingsQuery,
  useGetTenantQuery,
} from "metabase-enterprise/api";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";

import { TenantModelSelect } from "./TenantModelSelect";
import S from "./TenantPage.module.css";
import { TenantPromptEditor } from "./TenantPromptEditor";
import { TenantToolsTable } from "./TenantToolsTable";
import { tenantsUrl } from "./urls";

const PROMPT_EDITOR_HEIGHT = "12rem";

export function TenantPage() {
  const hasTenantSettings = useHasTenantSettings();

  if (!hasTenantSettings) {
    return <Navigate to={Urls.adminAiSettings()} replace />;
  }
  return <TenantPageContent />;
}

function TenantPageContent() {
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
    <Stack gap="md">
      <Link to={tenantsUrl(search)} className={S.backLink}>
        <Group gap="xxs">
          <Icon name="chevronleft" size={12} />
          <Text size="sm" c="text-secondary">{t`Tenants`}</Text>
        </Group>
      </Link>
      {/* A failed refetch keeps the data, and so the editors with their unsaved text. */}
      {tenant && tenantSettings ? (
        <TenantSettings
          // the prompt editors load their text only once
          key={tenant.id}
          tenant={tenant}
          settings={tenantSettings.find(
            ({ tenant_id }) => tenant_id === tenant.id,
          )}
        />
      ) : (
        <LoadingAndErrorWrapper loading={error == null} error={error} />
      )}
    </Stack>
  );
}

type TenantSettingsProps = {
  tenant: Tenant;
  settings: MetabotTenantSettings | undefined;
};

function TenantSettings({ tenant, settings }: TenantSettingsProps) {
  return (
    <SettingsPageWrapper title={tenant.name}>
      <SettingsSection title={t`Models`}>
        <TenantModelSelect
          tenant={tenant}
          settings={settings}
          column="default_model"
        />
        <TenantModelSelect
          tenant={tenant}
          settings={settings}
          column="mini_model"
        />
      </SettingsSection>
      <SettingsSection title={t`System prompts`}>
        <PromptField title={t`AI chat`}>
          <TenantPromptEditor
            tenant={tenant}
            settings={settings}
            column="chat_system_prompt"
            label={c("{0} is the name of a tenant")
              .t`AI chat prompt instructions for ${tenant.name}`}
          />
        </PromptField>
        <PromptField title={t`Natural language queries`}>
          <TenantPromptEditor
            tenant={tenant}
            settings={settings}
            column="nlq_system_prompt"
            label={c("{0} is the name of a tenant")
              .t`Natural language query prompt instructions for ${tenant.name}`}
          />
        </PromptField>
        <PromptField title={t`SQL generation`}>
          <TenantPromptEditor
            tenant={tenant}
            settings={settings}
            column="sql_system_prompt"
            label={c("{0} is the name of a tenant")
              .t`SQL generation prompt instructions for ${tenant.name}`}
          />
        </PromptField>
      </SettingsSection>
      <SettingsSection title={t`Tools`}>
        <TenantToolsTable tenant={tenant} />
      </SettingsSection>
    </SettingsPageWrapper>
  );
}

type PromptFieldProps = {
  title: string;
  children: ReactNode;
};

function PromptField({ title, children }: PromptFieldProps) {
  return (
    <Stack gap="sm">
      <Text fw="bold">{title}</Text>
      <Flex direction="column" h={PROMPT_EDITOR_HEIGHT}>
        {children}
      </Flex>
    </Stack>
  );
}
