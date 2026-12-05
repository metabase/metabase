import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { FormProvider } from "metabase/forms";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Navigate } from "metabase/router";
import { Alert, Icon } from "metabase/ui";
import type { DataApp, HttpRequestAction } from "metabase-types/api";

import { HttpActionCacheClearButton } from "../../components/HttpActionCache";
import {
  ErrorList,
  HttpActionFormFields,
} from "../../components/HttpActionForm";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  type HttpActionTestTarget,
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

import {
  HttpActionPageFrame,
  useHttpActionAccess,
} from "./HttpActionPageFrame";
import { HttpActionUsedBy } from "./HttpActionUsedBy";
import {
  type HttpActionPageTab,
  getHttpActionPageTab,
  getHttpActionPageTabUrl,
  getUnplacedErrorMessages,
} from "./tabs";

const NEW_ACTION_TABS: HttpActionPageTab[] = [
  "definition",
  "parameters",
  "response",
  "test",
];
const SAVED_ACTION_TABS: HttpActionPageTab[] = [...NEW_ACTION_TABS, "used-by"];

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
  usePageTitle(action?.name ?? t`New HTTP action`);
  const { values } = useFormikContext<HttpRequestFormValues>();
  const form = useHttpRequestForm(action);
  const { draft, errors, testBlocker } = form;
  const access = useHttpActionAccess(action);
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  // the draft as the test endpoint runs it, so a new action and unsaved changes can be tested too
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () => (draft !== undefined ? { action: draft } : undefined),
    [draft],
  );
  const definition =
    draft?.type === "http_action" ? draft.http_action : undefined;
  const parameterItems = useMemo(() => getParameterItems(values), [values]);
  const { lastRun } = testState;
  const isSavedActionCaching =
    action?.http_action.response?.cache !== undefined;

  const tabs = action === undefined ? NEW_ACTION_TABS : SAVED_ACTION_TABS;
  const tab = getHttpActionPageTab(tabSegment, tabs);
  if (tab === undefined) {
    return (
      <Navigate
        to={getHttpActionPageTabUrl(action?.id, "definition")}
        replace
      />
    );
  }

  const unplacedErrorMessages = getUnplacedErrorMessages(errors);

  return (
    <HttpActionPageFrame
      action={action}
      apps={apps}
      tabs={tabs}
      tab={tab}
      access={access}
      form={form}
      isTurningCacheOff={
        isSavedActionCaching &&
        values.http_action.response.cache?.ttl_seconds === undefined &&
        apps.length > 0
      }
      banners={
        unplacedErrorMessages.length > 0 && (
          <Alert color="error" icon={<Icon name="warning" />}>
            <ErrorList messages={unplacedErrorMessages} />
          </Alert>
        )
      }
    >
      <HttpActionFormFields errors={errors} readOnly={access.readOnly}>
        {match(tab)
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
          .with("used-by", () => <HttpActionUsedBy apps={apps} />)
          .exhaustive()}
      </HttpActionFormFields>
    </HttpActionPageFrame>
  );
}
