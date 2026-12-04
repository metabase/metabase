import { useCallback, useMemo, useRef, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { type Location, Navigate, useNavigate } from "metabase/router";
import { Alert, Icon, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useCreateHttpActionMutation,
  useUpdateHttpActionMutation,
} from "metabase-enterprise/api";
import type {
  DataApp,
  HttpActionDefinition,
  HttpRequestAction,
} from "metabase-types/api";

import type { HttpActionArchiveChange } from "../../components/HttpActionArchiveModal";
import {
  HttpActionCacheClearButton,
  useHttpActionCacheOffConfirmation,
} from "../../components/HttpActionCache";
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
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import {
  type HttpActionEditorDraft,
  getErrorMessages,
  getHttpActionEditorDraft,
  getHttpActionSaveErrors,
  getUnplacedErrorMessages,
  useHttpActionDraft,
} from "../../hooks/use-http-action-draft";
import {
  HTTP_ACTION_NAME_MAX_LENGTH,
  getEffectiveFailureWhen,
} from "../../utils";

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
    saveBlocker,
    testBlocker,
    isDirty,
    setDraft,
    setSaveErrors,
    setSaved,
    discardChanges,
  } = useHttpActionDraft({
    getInitialDraft: () =>
      getHttpActionEditorDraft(action?.name ?? "", action?.http_action),
    stored: action?.http_action,
  });
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const isArchived = action?.archived ?? false;
  const canWrite = !isRemoteSyncReadOnly && action?.can_write !== false;
  const readOnly = !canWrite || isArchived;
  const [createHttpAction, { isLoading: isCreating }] =
    useCreateHttpActionMutation();
  const [updateHttpAction, { isLoading: isUpdating }] =
    useUpdateHttpActionMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();
  const navigate = useNavigate();
  const isLeavingRef = useRef(false);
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
  const isTurningCacheOff =
    isSavedActionCaching &&
    draft.response.cacheTtlSeconds === undefined &&
    apps.length > 0;

  const actionId = action?.id;
  const tabs = action === undefined ? NEW_ACTION_TABS : SAVED_ACTION_TABS;
  const tab = getHttpActionPageTab(tabSegment, tabs);

  const leave = (url: string) => {
    isLeavingRef.current = true;
    navigate(url);
  };

  const { openArchiveModal, archiveModal } = useHttpActionArchiveModal({
    action,
    apps,
    hasUnsavedChanges: isDirty,
    onSuccess: (change: HttpActionArchiveChange) =>
      match(change)
        .with("archive", () => leave(Urls.dataStudioHttpActions()))
        .with("delete", () => leave(Urls.dataStudioArchivedHttpActions()))
        .with("restore", () => undefined)
        .exhaustive(),
  });

  const isLocationAllowed = useCallback(
    (location?: Location) =>
      location === undefined ||
      isLeavingRef.current ||
      tabs.some(
        (other) =>
          getHttpActionPageTabUrl(actionId, other) === location.pathname,
      ),
    [actionId, tabs],
  );

  const saveDraft = (
    submittedDraft: HttpActionEditorDraft,
    definition: HttpActionDefinition,
  ) =>
    action === undefined
      ? createHttpAction({
          name: submittedDraft.name,
          type: "http_action",
          http_action: definition,
        }).unwrap()
      : updateHttpAction({
          id: action.id,
          name: submittedDraft.name,
          http_action: definition,
        }).unwrap();

  const handleSave = async () => {
    const submittedDraft = draft;
    if (definition === undefined) {
      return;
    }
    try {
      const savedAction = await saveDraft(submittedDraft, definition);
      if (action === undefined) {
        sendSuccessToast(t`HTTP action created`);
        leave(getHttpActionPageTabUrl(savedAction.id, tab ?? "definition"));
      } else {
        setSaved(submittedDraft);
        sendSuccessToast(t`HTTP action updated`);
      }
    } catch (error) {
      const saveErrors = getHttpActionSaveErrors(error);
      setSaveErrors(submittedDraft, saveErrors);
      sendErrorToast(
        Object.keys(saveErrors).length > 0
          ? t`The HTTP action wasn't saved. Fix what's marked and save again.`
          : t`Failed to save the HTTP action: ${getErrorMessage(error)}`,
      );
    }
  };

  const { save, cacheOffModal } = useHttpActionCacheOffConfirmation({
    isTurningCacheOff,
    apps,
    onSave: handleSave,
  });

  const handleCancel = () => {
    if (action === undefined) {
      navigate(Urls.dataStudioHttpActions());
    } else {
      discardChanges();
    }
  };

  const setName = (name: string) =>
    setDraft((current) => ({ ...current, name }));

  if (tab === undefined) {
    return (
      <Navigate to={getHttpActionPageTabUrl(actionId, "definition")} replace />
    );
  }

  const unplacedErrorMessages = getUnplacedErrorMessages(errors);

  return (
    <>
      <PageContainer data-testid="http-action-page" gap="xl">
        <HttpActionHeader
          actionId={actionId}
          breadcrumb={action?.name ?? t`New HTTP action`}
          title={
            <Stack gap="xs">
              <PaneHeaderInput
                initialValue={draft.name}
                placeholder={t`Name`}
                maxLength={HTTP_ACTION_NAME_MAX_LENGTH}
                // optional, so that clearing it doesn't put back a name the draft no longer has
                isOptional
                readOnly={readOnly}
                onChange={setName}
                onContentChange={setName}
              />
              <HttpActionErrorList
                messages={getErrorMessages(errors, "name")}
              />
            </Stack>
          }
          tabs={tabs}
          errors={errors}
          appCount={action !== undefined ? apps.length : undefined}
          menu={
            action !== undefined &&
            !readOnly && (
              <HttpActionMoreMenu
                onArchive={() => openArchiveModal("archive")}
              />
            )
          }
          actions={
            !readOnly && (
              <PaneHeaderActions
                errorMessage={saveBlocker}
                isValid={saveBlocker === undefined}
                isDirty={isDirty || action === undefined}
                isSaving={isCreating || isUpdating}
                alwaysVisible={action === undefined}
                onSave={save}
                onCancel={handleCancel}
              />
            )
          }
        />
        {isRemoteSyncReadOnly && <ManagedInGitBanner />}
        {isArchived && (
          <HttpActionArchivedBanner
            canChange={canWrite}
            onChange={openArchiveModal}
          />
        )}
        {unplacedErrorMessages.length > 0 && (
          <Alert color="error" icon={<Icon name="warning" />}>
            <HttpActionErrorList messages={unplacedErrorMessages} />
          </Alert>
        )}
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
              isCaching={testDefinition?.response?.cache !== undefined}
              state={testState}
              onStateChange={setTestState}
            />
          ))
          .with("used-by", () => <HttpActionUsedBy apps={apps} />)
          .exhaustive()}
      </PageContainer>
      {archiveModal}
      {cacheOffModal}
      <LeaveRouteConfirmModal
        isEnabled={isDirty}
        isLocationAllowed={isLocationAllowed}
      />
    </>
  );
}
