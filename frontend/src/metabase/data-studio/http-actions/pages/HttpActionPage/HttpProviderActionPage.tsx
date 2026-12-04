import { useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { useListActionProvidersQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PanelHeaderTitle } from "metabase/common/data-studio/components/PaneHeader";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Navigate, useNavigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import {
  Alert,
  Card,
  Code,
  Group,
  Icon,
  Stack,
  Text,
  isValidIconName,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DataApp, HttpProviderAction } from "metabase-types/api";

import type { HttpActionArchiveChange } from "../../components/HttpActionArchiveModal";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  getProviderActionTestParameters,
} from "../../components/HttpActionTestPanel";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import { findProviderTemplate } from "../../utils";

import {
  HttpActionArchivedBanner,
  HttpActionHeader,
  HttpActionMoreMenu,
  useHttpActionArchiveModal,
} from "./HttpActionHeader";
import { HttpActionUsedBy } from "./HttpActionUsedBy";
import {
  type HttpActionPageTab,
  getHttpActionPageTab,
  getHttpActionPageTabUrl,
} from "./tabs";

const PROVIDER_ACTION_TABS: HttpActionPageTab[] = [
  "definition",
  "test",
  "used-by",
];

type HttpProviderActionPageProps = {
  action: HttpProviderAction;
  apps: DataApp[];
  tabSegment: string | undefined;
};

/** The page of an action of type `http_action_provider`, which shows what it configures without editing it. */
export function HttpProviderActionPage({
  action,
  apps,
  tabSegment,
}: HttpProviderActionPageProps) {
  usePageTitle(action.name);
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsRemoteSyncReadOnly,
  );
  const canChange = !isRemoteSyncReadOnly && action.can_write !== false;
  const {
    data: providers,
    isSuccess: hasProviders,
    isLoading: isLoadingProviders,
    error: providersError,
  } = useListActionProvidersQuery();
  const templateRef = action.http_action_provider.template;
  const found = findProviderTemplate(providers ?? [], templateRef);
  const navigate = useNavigate();
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  const tab = getHttpActionPageTab(tabSegment, PROVIDER_ACTION_TABS);
  const { openArchiveModal, archiveModal } = useHttpActionArchiveModal({
    action,
    apps,
    onSuccess: (change: HttpActionArchiveChange) =>
      match(change)
        .with("archive", () => navigate(Urls.dataStudioHttpActions()))
        .with("delete", () => navigate(Urls.dataStudioArchivedHttpActions()))
        .with("restore", () => undefined)
        .exhaustive(),
  });

  if (tab === undefined) {
    return (
      <Navigate to={getHttpActionPageTabUrl(action.id, "definition")} replace />
    );
  }

  return (
    <>
      <PageContainer data-testid="http-action-page" gap="xl">
        <HttpActionHeader
          actionId={action.id}
          breadcrumb={action.name}
          title={<PanelHeaderTitle>{action.name}</PanelHeaderTitle>}
          tabs={PROVIDER_ACTION_TABS}
          appCount={apps.length}
          menu={
            canChange &&
            !action.archived && (
              <HttpActionMoreMenu
                onArchive={() => openArchiveModal("archive")}
              />
            )
          }
        />
        {isRemoteSyncReadOnly && <ManagedInGitBanner />}
        {action.archived && (
          <HttpActionArchivedBanner
            canChange={canChange}
            onChange={openArchiveModal}
          />
        )}
        {action.status?.status === "broken" && (
          <HttpProviderActionBrokenBanner
            templateRef={templateRef}
            isTemplateUnknown={hasProviders && found === undefined}
            reasons={action.status.reasons}
          />
        )}
        {match(tab)
          .with("definition", () => (
            <HttpProviderActionSummary action={action} found={found} />
          ))
          .with("test", () =>
            hasProviders ? (
              <HttpActionTestPanel
                parameters={getProviderActionTestParameters(
                  found?.template,
                  action.http_action_provider,
                )}
                target={{ action_id: action.id }}
                state={testState}
                onStateChange={setTestState}
              />
            ) : (
              <LoadingAndErrorWrapper
                loading={isLoadingProviders}
                error={providersError}
              />
            ),
          )
          .otherwise(() => (
            <HttpActionUsedBy apps={apps} />
          ))}
      </PageContainer>
      {archiveModal}
    </>
  );
}

type HttpProviderActionBrokenBannerProps = {
  templateRef: string;
  isTemplateUnknown: boolean;
  reasons: string[];
};

function HttpProviderActionBrokenBanner({
  templateRef,
  isTemplateUnknown,
  reasons,
}: HttpProviderActionBrokenBannerProps) {
  const applicationName = useSelector(getApplicationName);

  return (
    <Alert
      variant="light"
      color="error"
      icon={<Icon name="warning" />}
      title={t`This action is broken`}
    >
      <Stack gap="xs">
        {isTemplateUnknown ? (
          <Text>{t`The template ${templateRef} is unknown to this ${applicationName}.`}</Text>
        ) : (
          reasons.map((reason) => <Text key={reason}>{reason}</Text>)
        )}
        <Text>{t`To fix it, choose a valid template in git, or archive the action.`}</Text>
      </Stack>
    </Alert>
  );
}

type HttpProviderActionSummaryProps = {
  action: HttpProviderAction;
  found: ReturnType<typeof findProviderTemplate>;
};

function HttpProviderActionSummary({
  action: { http_action_provider: definition },
  found,
}: HttpProviderActionSummaryProps) {
  return (
    <Stack gap="2.5rem" data-testid="http-provider-action-summary">
      <TitleSection
        label={t`Template`}
        withCard={false}
        description={t`A template that this instance ships defines the request, the parameters and the response.`}
      >
        <Card withBorder>
          {found !== undefined ? (
            <Group gap="md" wrap="nowrap" align="flex-start">
              {isValidIconName(found.provider.icon) && (
                <Icon name={found.provider.icon} size={24} />
              )}
              <Stack gap="xs">
                <Text c="text-secondary">{found.provider.name}</Text>
                <Text fw="bold">{found.template.name}</Text>
                <Text>{found.template.description}</Text>
              </Stack>
            </Group>
          ) : (
            <Code>{definition.template}</Code>
          )}
        </Card>
      </TitleSection>
      <HttpProviderEntries
        label={t`Config`}
        emptyMessage={t`No config values`}
        entries={Object.entries(definition.config ?? {})}
      />
      <HttpProviderEntries
        label={t`Secret bindings`}
        emptyMessage={t`Each secret slot reads the secret it names.`}
        entries={Object.entries(definition.secrets ?? {})}
      />
      <HttpProviderEntries
        label={t`Variable bindings`}
        emptyMessage={t`Each variable slot reads the variable it names.`}
        entries={Object.entries(definition.env ?? {})}
      />
    </Stack>
  );
}

type HttpProviderEntriesProps = {
  label: string;
  emptyMessage: string;
  entries: [string, string | number | boolean][];
};

function HttpProviderEntries({
  label,
  emptyMessage,
  entries,
}: HttpProviderEntriesProps) {
  return (
    <TitleSection label={label} withCard={false}>
      {entries.length > 0 ? (
        <Card p={0} withBorder>
          <Stack component="dl" gap={0} m={0}>
            {entries.map(([key, value]) => (
              <Group key={key} gap="md" px="lg" py="sm" wrap="nowrap">
                <Text component="dt" w="12rem" fw="bold">
                  {key}
                </Text>
                <Text component="dd" m={0}>
                  {String(value)}
                </Text>
              </Group>
            ))}
          </Stack>
        </Card>
      ) : (
        <Text c="text-secondary">{emptyMessage}</Text>
      )}
    </TitleSection>
  );
}
