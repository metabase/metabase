import { useFormikContext } from "formik";
import { type ReactNode, useCallback, useRef } from "react";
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
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { type Location, useNavigate } from "metabase/router";
import { Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useCreateHttpActionMutation,
  useUpdateHttpActionMutation,
} from "metabase-enterprise/api";
import type { DataApp, HttpAction } from "metabase-types/api";

import type { HttpActionArchiveChange } from "../../components/HttpActionArchiveModal";
import { useHttpActionCacheOffConfirmation } from "../../components/HttpActionCache";
import {
  ErrorList,
  type HttpActionFormState,
  getErrorMessages,
  getSaveErrors,
} from "../../components/HttpActionForm";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import { HTTP_ACTION_NAME_MAX_LENGTH } from "../../utils";

import {
  HttpActionArchivedBanner,
  HttpActionHeader,
  HttpActionMoreMenu,
  useHttpActionArchiveModal,
} from "./HttpActionHeader";
import { type HttpActionPageTab, getHttpActionPageTabUrl } from "./tabs";

/** Whether the user may change `action`, undefined for a new action. */
export function useHttpActionAccess(action: HttpAction | undefined) {
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const isArchived = action?.archived ?? false;
  const canWrite = !isRemoteSyncReadOnly && action?.can_write !== false;
  return {
    isRemoteSyncReadOnly,
    isArchived,
    canWrite,
    readOnly: !canWrite || isArchived,
  };
}

type HttpActionPageFrameProps<V> = {
  action: HttpAction | undefined;
  apps: DataApp[];
  tabs: HttpActionPageTab[];
  tab: HttpActionPageTab;
  newTemplateRef?: string;
  access: ReturnType<typeof useHttpActionAccess>;
  /** The state of the page's form, inside whose `FormProvider` the frame is. */
  form: HttpActionFormState<V>;
  isTurningCacheOff: boolean;
  /** Shown after the archived banner. */
  banners?: ReactNode;
  children: ReactNode;
};

/** The header, banners, save and leave confirmation of an action's page, around its tab. */
export function HttpActionPageFrame<V extends { name: string }>({
  action,
  apps,
  tabs,
  tab,
  newTemplateRef,
  access: { isRemoteSyncReadOnly, isArchived, canWrite, readOnly },
  form: { draft, errors, isDirty, saveBlocker, onSaved, onSaveRefused, cancel },
  isTurningCacheOff,
  banners,
  children,
}: HttpActionPageFrameProps<V>) {
  const { values, setFieldValue } = useFormikContext<V>();
  const setName = (name: string) => setFieldValue("name", name);
  const [createHttpAction, { isLoading: isCreating }] =
    useCreateHttpActionMutation();
  const [updateHttpAction, { isLoading: isUpdating }] =
    useUpdateHttpActionMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();
  const navigate = useNavigate();
  const isLeavingRef = useRef(false);
  const actionId = action?.id;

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

  const handleSave = async () => {
    if (draft === undefined) {
      return;
    }
    try {
      if (action === undefined) {
        const savedAction = await createHttpAction({
          name: values.name,
          ...draft,
        }).unwrap();
        sendSuccessToast(t`HTTP action created`);
        leave(getHttpActionPageTabUrl(savedAction.id, tab));
      } else {
        const { type: _type, ...definition } = draft;
        const savedAction = await updateHttpAction({
          id: action.id,
          name: values.name,
          ...definition,
        }).unwrap();
        onSaved(values, savedAction);
        sendSuccessToast(t`HTTP action updated`);
      }
    } catch (error) {
      const saveErrors = getSaveErrors(error);
      onSaveRefused(values, saveErrors);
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
                initialValue={values.name}
                placeholder={t`Name`}
                maxLength={HTTP_ACTION_NAME_MAX_LENGTH}
                // optional, so that clearing it doesn't put back a name the draft no longer has
                isOptional
                readOnly={readOnly}
                onChange={setName}
                onContentChange={setName}
              />
              <ErrorList messages={getErrorMessages(errors, "name")} />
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
                onCancel={() =>
                  action === undefined
                    ? navigate(Urls.dataStudioHttpActions())
                    : cancel()
                }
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
        {banners}
        {children}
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
