import { useCallback, useMemo, useRef, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useMetadataToasts } from "metabase/common/hooks";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { type Location, Navigate, useNavigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Card, Center, Code, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useCreateHttpActionMutation,
  useListActionProvidersQuery,
  useUpdateHttpActionMutation,
} from "metabase-enterprise/api";
import type {
  DataApp,
  HttpProviderAction,
  ResolvedHttpAction,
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
  getProviderActionTestParameters,
} from "../../components/HttpActionTestPanel";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import {
  TemplateActionDefinition,
  TemplateActionDetachModal,
} from "../../components/TemplateActionDefinition";
import {
  getErrorMessages,
  getHttpActionSaveErrors,
} from "../../hooks/use-http-action-draft";
import {
  type HttpProviderActionEditorDraft,
  type HttpProviderActionResolution,
  useHttpProviderActionDraft,
} from "../../hooks/use-http-provider-action-draft";
import {
  HTTP_ACTION_NAME_MAX_LENGTH,
  findProviderTemplate,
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

const NEW_ACTION_TABS: HttpActionPageTab[] = ["definition", "test"];
const SAVED_ACTION_TABS: HttpActionPageTab[] = [...NEW_ACTION_TABS, "used-by"];

type HttpProviderActionPageProps = {
  /** Undefined for a new action. */
  action: HttpProviderAction | undefined;
  /** The template, `provider/template`: the action's, or the one a new action starts from. */
  templateRef: string;
  apps: DataApp[];
  tabSegment: string | undefined;
};

/** The page of an action of type `http_action_provider`, which edits its config, bindings and narrowing. */
export function HttpProviderActionPage({
  action,
  templateRef,
  apps,
  tabSegment,
}: HttpProviderActionPageProps) {
  usePageTitle(action?.name ?? t`New HTTP action`);
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const isArchived = action?.archived ?? false;
  const canWrite = !isRemoteSyncReadOnly && action?.can_write !== false;
  const readOnly = !canWrite || isArchived;
  const {
    data: providers,
    isSuccess: hasProviders,
    isLoading: isLoadingProviders,
    error: providersError,
  } = useListActionProvidersQuery();
  const found = findProviderTemplate(providers ?? [], templateRef);
  const {
    draft,
    definition,
    errors,
    saveBlocker,
    testBlocker,
    isDirty,
    resolution,
    setDraft,
    setSaveErrors,
    setSaved,
    discardChanges,
  } = useHttpProviderActionDraft({
    getInitialDraft: () => ({
      name: action?.name ?? "",
      definition: action?.http_action_provider ?? { template: templateRef },
    }),
    stored: action?.http_action_provider,
    template: found?.template,
  });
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
  const [detachingResolved, setDetachingResolved] =
    useState<ResolvedHttpAction>();
  const testTarget = useMemo<HttpActionTestTarget | undefined>(
    () =>
      testBlocker === undefined
        ? {
            action: {
              type: "http_action_provider",
              http_action_provider: definition,
            },
          }
        : undefined,
    [testBlocker, definition],
  );

  // a template without a cache keeps no result, whatever the action's `cache` says
  const templateCache = found?.template.response.cache;
  const isSavedActionCaching =
    templateCache !== undefined &&
    action !== undefined &&
    action.http_action_provider.cache !== false;
  const isTurningCacheOff =
    isSavedActionCaching && definition.cache === false && apps.length > 0;

  const actionId = action?.id;
  const newTemplateRef = action === undefined ? templateRef : undefined;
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
          getHttpActionPageTabUrl(actionId, other, newTemplateRef) ===
          location.pathname,
      ),
    [actionId, newTemplateRef, tabs],
  );

  const saveDraft = (submittedDraft: HttpProviderActionEditorDraft) =>
    action === undefined
      ? createHttpAction({
          name: submittedDraft.name,
          type: "http_action_provider",
          http_action_provider: definition,
        }).unwrap()
      : updateHttpAction({
          id: action.id,
          name: submittedDraft.name,
          http_action_provider: definition,
        }).unwrap();

  const handleSave = async () => {
    const submittedDraft = draft;
    try {
      const savedAction = await saveDraft(submittedDraft);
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
      <Navigate
        to={getHttpActionPageTabUrl(actionId, "definition", newTemplateRef)}
        replace
      />
    );
  }

  if (action === undefined && hasProviders && found === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          error={t`The template ${templateRef} doesn't exist.`}
        />
      </Center>
    );
  }

  const providersLoader = (
    <LoadingAndErrorWrapper
      loading={isLoadingProviders}
      error={providersError}
    />
  );

  return (
    <>
      <PageContainer data-testid="http-action-page" gap="xl">
        <HttpActionHeader
          actionId={actionId}
          templateRef={newTemplateRef}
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
        {action?.status?.status === "broken" && (
          <HttpProviderActionBrokenBanner
            templateRef={templateRef}
            isTemplateUnknown={hasProviders && found === undefined}
            reasons={action.status.reasons}
          />
        )}
        {match(tab)
          .with("definition", () => {
            if (found === undefined) {
              return hasProviders ? (
                <UnknownTemplateSection templateRef={templateRef} />
              ) : (
                providersLoader
              );
            }
            return (
              <TemplateActionDefinition
                provider={found.provider}
                template={found.template}
                definition={draft.definition}
                resolution={resolution}
                resolveBlocker={testBlocker}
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
                detach={
                  action !== undefined && !readOnly
                    ? {
                        blocker: getDetachBlocker(
                          isDirty,
                          resolution,
                          testBlocker,
                        ),
                        onDetach: () =>
                          setDetachingResolved(
                            resolution.isCurrent
                              ? resolution.resolved
                              : undefined,
                          ),
                      }
                    : undefined
                }
                onChange={(nextDefinition) =>
                  setDraft((current) => ({
                    ...current,
                    definition: nextDefinition,
                  }))
                }
              />
            );
          })
          .with("test", () =>
            hasProviders ? (
              <HttpActionTestPanel
                parameters={getProviderActionTestParameters(
                  found?.template,
                  definition,
                )}
                target={testTarget}
                // a template action can't override the response, so its template's conditions are its own
                failureWhen={getEffectiveFailureWhen(
                  found?.template.request.body?.type,
                  found?.template.response.failure_when,
                )}
                blocker={testBlocker}
                isCaching={
                  templateCache !== undefined && definition.cache !== false
                }
                state={testState}
                onStateChange={setTestState}
              />
            ) : (
              providersLoader
            ),
          )
          .otherwise(() => (
            <HttpActionUsedBy apps={apps} />
          ))}
      </PageContainer>
      {archiveModal}
      {cacheOffModal}
      {action !== undefined && detachingResolved !== undefined && (
        <TemplateActionDetachModal
          action={action}
          resolved={detachingResolved}
          onClose={() => setDetachingResolved(undefined)}
        />
      )}
      <LeaveRouteConfirmModal
        isEnabled={isDirty}
        isLocationAllowed={isLocationAllowed}
      />
    </>
  );
}

/** Why the saved, unchanged action can't be detached yet; undefined when it can. */
function getDetachBlocker(
  isDirty: boolean,
  { isCurrent, error }: HttpProviderActionResolution,
  resolveBlocker: string | undefined,
): string | undefined {
  if (isDirty) {
    return t`Save or discard your changes to detach.`;
  }
  if (resolveBlocker !== undefined) {
    return resolveBlocker;
  }
  if (error !== undefined) {
    return _.isEmpty(getHttpActionSaveErrors(error))
      ? t`The request couldn't be resolved, so the action can't be detached.`
      : t`Fix what's marked to detach.`;
  }
  return isCurrent ? undefined : t`Wait for the request to resolve.`;
}

type UnknownTemplateSectionProps = {
  templateRef: string;
};

function UnknownTemplateSection({ templateRef }: UnknownTemplateSectionProps) {
  return (
    <TitleSection label={t`Template`} withCard={false} asRegion>
      <Card withBorder>
        <Code>{templateRef}</Code>
      </Card>
    </TitleSection>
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
