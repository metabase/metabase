import { useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { DependencyGraphTab } from "metabase/common/data-studio/components/DependencyGraphTab";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { ActionBreadcrumbs } from "metabase/data-studio/actions/components/ActionBreadcrumbs";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Navigate } from "metabase/router";
import { Alert, Center, Icon, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListHttpServicesQuery } from "metabase-enterprise/api";
import type { HttpAction } from "metabase-types/api";

import {
  HttpActionTestPanel,
  type HttpActionTestState,
} from "../../components/HttpActionTestPanel";
import { DescriptionRow } from "../../components/HttpDefinitionParts";
import { HttpParametersDefinition } from "../../components/HttpParametersDefinition";
import { HttpRequestDefinition } from "../../components/HttpRequestDefinition";
import {
  HttpResponseDefinition,
  getFailureWhenInEffect,
} from "../../components/HttpResponseDefinition";
import { HTTP_ACTION_ICON_NAME, getTabOfSegment } from "../../utils";

type HttpActionPageTab = "definition" | Urls.DataStudioHttpActionTab;

const TABS: HttpActionPageTab[] = [
  "definition",
  "parameters",
  "response",
  "test",
];

const TAB_LABELS: Record<HttpActionPageTab, () => string> = {
  definition: () => t`Definition`,
  parameters: () => t`Parameters`,
  response: () => t`Response`,
  test: () => t`Test`,
  dependencies: () => t`Dependencies`,
};

type HttpActionPageProps = {
  action: HttpAction;
  /** The URL's `:tab` segment. */
  tab: string | undefined;
};

/**
 * The page of an HTTP action, at its Data actions URL: its description and its part of the request, its parameters and
 * how it reads the response, each after what its service gives every action of it, or nothing when that service is
 * missing; a test of the action; and, with the dependencies feature, the action in the dependency graph. Another `:tab`
 * segment redirects to the Definition tab.
 */
export function HttpActionPage({
  action,
  tab: tabSegment,
}: HttpActionPageProps) {
  const { data: services, isLoading, error } = useListHttpServicesQuery();
  usePageTitle(action.name);
  const definition = action.http_action;
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });

  if (isLoading || error !== undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  const getTabUrl = (tab: HttpActionPageTab) =>
    Urls.dataStudioHttpAction(
      action.id,
      tab === "definition" ? undefined : tab,
    );
  const tabs: HttpActionPageTab[] = PLUGIN_DEPENDENCIES.isEnabled
    ? [...TABS, "dependencies"]
    : TABS;
  const tab = getTabOfSegment(tabSegment, tabs);
  if (tab === undefined) {
    return <Navigate to={getTabUrl("definition")} replace />;
  }

  const service = services?.find(
    (service) => service.entity_id === definition.service,
  );
  const { request, response } = definition;
  const bodyType = request.body?.type;

  return (
    <PageContainer data-testid="http-action-page" gap="xl">
      <PaneHeader
        title={<PanelHeaderTitle>{action.name}</PanelHeaderTitle>}
        icon={HTTP_ACTION_ICON_NAME}
        tabs={
          <PillTabNavigation
            tabs={tabs.map((other) => ({
              label: TAB_LABELS[other](),
              to: getTabUrl(other),
            }))}
          />
        }
        breadcrumbs={
          <ActionBreadcrumbs action={action}>{action.name}</ActionBreadcrumbs>
        }
        data-testid="http-action-header"
      />
      <Alert
        variant="light"
        icon={<Icon name="info" />}
        title={t`Managed in git`}
        flex="none"
      >
        {t`This HTTP action is defined in the synced repository. Change it there.`}
      </Alert>
      {action.archived && (
        <Alert
          variant="light"
          color="warning"
          icon={<Icon name="archive" />}
          title={t`This HTTP action is archived`}
          flex="none"
        >
          {t`Apps can't run it until it's restored.`}
        </Alert>
      )}
      {match(tab)
        .with("definition", () => (
          <Stack gap="2.5rem">
            <DataTestSection label={t`Description`}>
              <MetadataCard>
                <DescriptionRow description={action.description} />
              </MetadataCard>
            </DataTestSection>
            <HttpRequestDefinition
              request={request}
              service={service}
              templateNames={action.template_names}
            />
          </Stack>
        ))
        .with("parameters", () => (
          <HttpParametersDefinition
            definition={definition}
            templateNames={action.template_names}
            definitionUrl={getTabUrl("definition")}
          />
        ))
        .with("response", () => (
          <HttpResponseDefinition
            response={response}
            inherited={service?.response}
            isGraphqlBody={bodyType === "graphql"}
            actionCache={{
              action,
              mayWrite: request.method === "POST" && bodyType !== "graphql",
            }}
            testRun={testState.lastRun?.run}
          />
        ))
        .with("test", () => (
          <HttpActionTestPanel
            actionId={action.id}
            parameters={definition.parameters ?? []}
            failureWhen={
              getFailureWhenInEffect(
                response?.failure_when,
                service?.response?.failure_when,
                bodyType === "graphql",
              )?.value ?? []
            }
            // an action caches what its service does, unless it turns that off
            isCaching={
              service?.response?.cache !== undefined &&
              response?.cache !== false
            }
            state={testState}
            onStateChange={setTestState}
          />
        ))
        .with("dependencies", () => (
          <DependencyGraphTab
            baseUrl={getTabUrl("dependencies")}
            entry={{ id: action.id, type: "action" }}
          />
        ))
        .exhaustive()}
    </PageContainer>
  );
}
