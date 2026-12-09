import { useMemo, useState } from "react";
import { match } from "ts-pattern";

import type { DataApp, HttpAction, HttpService } from "metabase-types/api";

import {
  HttpActionTestPanel,
  type HttpActionTestState,
} from "../../components/HttpActionTestPanel";
import { HttpParametersEditor } from "../../components/HttpParametersEditor";
import { HttpRequestEditor } from "../../components/HttpRequestEditor";
import { HttpResponseEditor } from "../../components/HttpResponseEditor";
import { getEffectiveFailureWhen, getParameterItems } from "../../utils";

import { HttpActionPageFrame } from "./HttpActionPageFrame";
import { getHttpActionPageTabUrl } from "./tabs";

const TABS = ["definition", "parameters", "response", "test"] as const;

type HttpRequestActionPageProps = {
  app: DataApp;
  action: HttpAction;
  /** Undefined when the service the action names is missing. */
  service: HttpService | undefined;
  tabSegment: string | undefined;
};

/**
 * The page of an HTTP action: its part of the request, its parameters and how it reads the response, each after what
 * its service gives every action of it, and a test of the action.
 */
export function HttpRequestActionPage({
  app,
  action,
  service,
  tabSegment,
}: HttpRequestActionPageProps) {
  const definition = action.http_action;
  const parameters = useMemo(
    () => getParameterItems(definition).map(({ parameter }) => parameter),
    [definition],
  );
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  const { request, response } = definition;
  const bodyType = request.body?.type;

  return (
    <HttpActionPageFrame
      app={app}
      action={action}
      tabs={TABS}
      tabSegment={tabSegment}
    >
      {(tab) =>
        match(tab)
          .with("definition", () => (
            <HttpRequestEditor request={request} service={service} />
          ))
          .with("parameters", () => (
            <HttpParametersEditor
              definition={definition}
              definitionUrl={getHttpActionPageTabUrl(
                app,
                action.id,
                "definition",
              )}
            />
          ))
          .with("response", () => (
            <HttpResponseEditor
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
              failureWhen={getEffectiveFailureWhen(
                bodyType,
                response?.failure_when ?? service?.response?.failure_when,
              )}
              // an action caches what its service does, unless it turns that off
              isCaching={
                service?.response?.cache !== undefined &&
                response?.cache !== false
              }
              state={testState}
              onStateChange={setTestState}
            />
          ))
          .exhaustive()
      }
    </HttpActionPageFrame>
  );
}
