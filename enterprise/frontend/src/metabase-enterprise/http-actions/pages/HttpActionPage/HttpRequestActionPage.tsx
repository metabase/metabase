import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import _ from "underscore";

import { FormProvider } from "metabase/forms";
import { Alert, Icon } from "metabase/ui";
import type { DataApp, HttpRequestAction } from "metabase-types/api";

import { HttpActionCacheClearButton } from "../../components/HttpActionCache";
import { ErrorList } from "../../components/HttpActionForm";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  type HttpActionTestTarget,
  getDraftTestTarget,
  isTestRequestChanged,
} from "../../components/HttpActionTestPanel";
import { HttpParametersEditor } from "../../components/HttpParametersEditor";
import { HttpRequestEditor } from "../../components/HttpRequestEditor";
import { HttpResponseEditor } from "../../components/HttpResponseEditor";
import {
  type HttpRequestFormValues,
  getParameterItems,
  toFormValues,
  useHttpRequestForm,
} from "../../hooks/use-http-request-form";
import { getEffectiveFailureWhen } from "../../utils";

import { HttpActionPageFrame } from "./HttpActionPageFrame";
import { getUnplacedErrorMessages } from "./tabs";

const TABS = ["definition", "parameters", "response", "test"] as const;

type HttpRequestActionPageProps = {
  /** Undefined for a new action. */
  action: HttpRequestAction | undefined;
  apps: DataApp[];
  tabSegment: string | undefined;
};

/** The page of an action of type `http_action`, which edits its definition, parameters and response. */
export function HttpRequestActionPage(props: HttpRequestActionPageProps) {
  const { action } = props;
  // the values the page opens with; a save makes the saved values the form's own, not a refetched action's
  const [initialValues] = useState(() =>
    toFormValues(action?.name ?? "", action?.http_action),
  );
  return (
    <FormProvider initialValues={initialValues} onSubmit={_.noop}>
      <HttpRequestActionForm {...props} />
    </FormProvider>
  );
}

function HttpRequestActionForm({
  action,
  apps,
  tabSegment,
}: HttpRequestActionPageProps) {
  const { values } = useFormikContext<HttpRequestFormValues>();
  const form = useHttpRequestForm(action);
  const { draft, errors, testBlocker } = form;
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  // the draft as the test endpoint runs it, so a new action and unsaved changes can be tested too
  const actionId = action?.id;
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () =>
      draft !== undefined ? getDraftTestTarget(draft, actionId) : undefined,
    [draft, actionId],
  );
  const definition =
    draft?.type === "http_action" ? draft.http_action : undefined;
  const parameterItems = useMemo(() => getParameterItems(values), [values]);
  const { lastRun } = testState;
  const isSavedActionCaching =
    action?.http_action.response?.cache !== undefined;
  const unplacedErrorMessages = getUnplacedErrorMessages(errors);

  return (
    <HttpActionPageFrame
      action={action}
      apps={apps}
      tabs={TABS}
      tabSegment={tabSegment}
      form={form}
      isTurningCacheOff={
        isSavedActionCaching &&
        values.http_action.response.cache?.ttl_seconds === undefined
      }
      banners={
        unplacedErrorMessages.length > 0 && (
          <Alert color="error" icon={<Icon name="warning" />}>
            <ErrorList messages={unplacedErrorMessages} />
          </Alert>
        )
      }
    >
      {(tab) =>
        match(tab)
          .with("definition", () => <HttpRequestEditor />)
          .with("parameters", () => <HttpParametersEditor />)
          .with("response", () => (
            <HttpResponseEditor
              testRun={lastRun?.run}
              isTestRunStale={
                lastRun !== undefined &&
                isTestRequestChanged(lastRun.target, testTarget)
              }
              cacheActions={
                action !== undefined &&
                isSavedActionCaching && (
                  <HttpActionCacheClearButton
                    actionId={action.id}
                    invalidatedAt={action.cache_invalidated_at}
                  />
                )
              }
            />
          ))
          .with("test", () => (
            <HttpActionTestPanel
              parameters={parameterItems.map(({ parameter }) => parameter)}
              target={testTarget}
              failureWhen={getEffectiveFailureWhen(
                definition?.request.body?.type,
                definition?.response?.failure_when,
              )}
              blocker={testBlocker}
              isCaching={definition?.response?.cache !== undefined}
              state={testState}
              onStateChange={setTestState}
            />
          ))
          .exhaustive()
      }
    </HttpActionPageFrame>
  );
}
