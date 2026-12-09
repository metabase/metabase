import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Navigate } from "metabase/router";
import { Alert, Center, Icon } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListHttpServicesQuery } from "metabase-enterprise/api";
import { DataAppItemHeader } from "metabase-enterprise/data-apps/data-studio/components/DataAppItemHeader";
import type { DataApp, HttpAction } from "metabase-types/api";

import { DependencyGraphTab } from "../../components/DependencyGraphTab";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
} from "../../components/HttpActionTestPanel";
import { getValueInEffect } from "../../components/HttpDefinitionParts";
import { HttpParametersDefinition } from "../../components/HttpParametersDefinition";
import { HttpRequestDefinition } from "../../components/HttpRequestDefinition";
import { HttpResponseDefinition } from "../../components/HttpResponseDefinition";
import {
  GRAPHQL_DEFAULT_FAILURE_WHEN,
  HTTP_ACTION_ICON_NAME,
  getParameterItems,
  getTabOfSegment,
} from "../../utils";

type HttpActionPageTab = "definition" | Urls.DataStudioDataAppHttpActionTab;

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
  app: DataApp;
  action: HttpAction;
  /** The URL's `:tab` segment. */
  tab: string | undefined;
};

/**
 * The page of the app's HTTP action: its part of the request, its parameters and how it reads the response, each after
 * what its service gives every action of it, or nothing when that service is missing; a test of the action; and, with
 * the dependencies feature, the action in the dependency graph. Another `:tab` segment redirects to the Definition tab.
 */
export function HttpActionPage({
  app,
  action,
  tab: tabSegment,
}: HttpActionPageProps) {
  const { data: services, isLoading, error } = useListHttpServicesQuery();
  usePageTitle(action.name);
  const definition = action.http_action;
  const parameters = useMemo(
    () => getParameterItems(definition).map(({ parameter }) => parameter),
    [definition],
  );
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
    Urls.dataStudioDataAppAction(
      app.slug,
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
      <DataAppItemHeader
        app={app}
        name={action.name}
        icon={HTTP_ACTION_ICON_NAME}
        sectionName={t`Actions`}
        sectionUrl={Urls.dataStudioDataAppActions(app.slug)}
        tabs={tabs.map((other) => ({
          label: TAB_LABELS[other](),
          to: getTabUrl(other),
        }))}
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
          <HttpRequestDefinition request={request} service={service} />
        ))
        .with("parameters", () => (
          <HttpParametersDefinition
            definition={definition}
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
            parameters={parameters}
            failureWhen={
              getValueInEffect(
                response?.failure_when,
                service?.response?.failure_when,
                bodyType === "graphql"
                  ? GRAPHQL_DEFAULT_FAILURE_WHEN
                  : undefined,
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
