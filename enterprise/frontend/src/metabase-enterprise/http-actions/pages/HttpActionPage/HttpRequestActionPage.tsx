import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";
import { Navigate } from "metabase/router";
import { Alert, Icon } from "metabase/ui";
import type { DataApp, HttpRequestAction } from "metabase-types/api";

import { HttpActionCacheClearButton } from "../../components/HttpActionCache";
import { HttpActionErrorList } from "../../components/HttpActionErrorList";
import {
  HttpActionTestPanel,
  type HttpActionTestState,
  type HttpActionTestTarget,
  isTestRequestChanged,
} from "../../components/HttpActionTestPanel";
import { HttpParametersEditor } from "../../components/HttpParametersEditor";
import {
  HttpRequestEditor,
  type HttpRequestEditorValue,
} from "../../components/HttpRequestEditor";
import { HttpResponseEditor } from "../../components/HttpResponseEditor";
import {
  getHttpActionEditorDraft,
  getUnplacedErrorMessages,
  useHttpActionDraft,
} from "../../hooks/use-http-action-draft";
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
export function HttpRequestActionPage({
  action,
  apps,
  tabSegment,
}: HttpRequestActionPageProps) {
  usePageTitle(action?.name ?? t`New HTTP action`);
  const {
    draft,
    definition,
    parameterItems,
    errors,
    testBlocker,
    ...draftState
  } = useHttpActionDraft({
    getInitialDraft: () =>
      getHttpActionEditorDraft(action?.name ?? "", action?.http_action),
    stored: action?.http_action,
  });
  const access = useHttpActionAccess(action);
  const { readOnly } = access;
  const [testState, setTestState] = useState<HttpActionTestState>({
    values: {},
  });
  // the draft as the test endpoint runs it, so a new action and unsaved changes can be tested too
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () =>
      definition !== undefined
        ? { action: { type: "http_action", http_action: definition } }
        : undefined,
    [definition],
  );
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
  const { setDraft } = draftState;

  return (
    <HttpActionPageFrame
      {...draftState}
      action={action}
      apps={apps}
      tabs={tabs}
      tab={tab}
      access={access}
      draft={draft}
      errors={errors}
      isTurningCacheOff={
        isSavedActionCaching &&
        draft.response.cacheTtlSeconds === undefined &&
        apps.length > 0
      }
      getDefinitionBody={() =>
        definition !== undefined
          ? { type: "http_action", http_action: definition }
          : undefined
      }
      banners={
        unplacedErrorMessages.length > 0 && (
          <Alert color="error" icon={<Icon name="warning" />}>
            <HttpActionErrorList messages={unplacedErrorMessages} />
          </Alert>
        )
      }
    >
      {match(tab)
        .with("definition", () => (
          <HttpRequestEditor
            value={draft}
            parameterSlugs={parameterItems.map(
              ({ parameter }) => parameter.slug,
            )}
            errors={errors}
            readOnly={readOnly}
            onChange={(value: HttpRequestEditorValue) =>
              setDraft((current) => ({ ...current, ...value }))
            }
          />
        ))
        .with("parameters", () => (
          <HttpParametersEditor
            items={parameterItems}
            errors={errors}
            readOnly={readOnly}
            onChange={(parameters) =>
              setDraft((current) => ({ ...current, parameters }))
            }
          />
        ))
        .with("response", () => (
          <HttpResponseEditor
            response={draft.response}
            request={draft.request}
            testRun={lastRun?.run}
            isTestRunStale={
              lastRun !== undefined &&
              isTestRequestChanged(lastRun.target, testTarget)
            }
            errors={errors}
            readOnly={readOnly}
            cacheActions={
              action !== undefined &&
              isSavedActionCaching && (
                <HttpActionCacheClearButton
                  actionId={action.id}
                  invalidatedAt={action.cache_invalidated_at}
                />
              )
            }
            onChange={(response) =>
              setDraft((current) => ({ ...current, response }))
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
    </HttpActionPageFrame>
  );
}
