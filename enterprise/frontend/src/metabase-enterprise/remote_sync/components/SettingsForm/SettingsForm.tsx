import { useFormikContext } from "formik";
import type { ReactNode } from "react";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useHasTokenFeature, useToast } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import {
  getSettings,
  useGetAdminSettingsDetailsQuery,
  useSetting,
} from "metabase/settings";
import {
  CollapsibleSettingsSection,
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Button, Divider, Group, Stack, Text } from "metabase/ui";
import {
  useGetRemoteSyncHasSyncedContentQuery,
  useListAllCustomVizPluginsQuery,
  useListWorktreesQuery,
  useUpdateRemoteSyncSettingsMutation,
} from "metabase-enterprise/api";
import type {
  CollectionItem,
  GitSyncMode,
  ListCollectionItemsRequest,
  RemoteSyncTaskId,
} from "metabase-types/api";
import { isRemoteSyncUnsyncedDependenciesError } from "metabase-types/guards";

import {
  trackBranchSwitched,
  trackRemoteSyncSettingsChanged,
} from "../../analytics";
import type { SettingsFormValues } from "../../types";
import { SyncTaskModal } from "../SyncTaskModal";

import { AutoImportSwitch } from "./AutoImportSwitch";
import { BranchInput } from "./BranchInput";
import { CustomVizSwitch } from "./CustomVizSwitch";
import { LibrarySwitch } from "./LibrarySwitch";
import { MainCollectionList } from "./MainCollectionList";
import { MarkOfficialSwitch } from "./MarkOfficialSwitch";
import { ProtectMainBranchSwitch } from "./ProtectMainBranchSwitch";
import { PullChangesButton } from "./PullChangesButton";
import { SyncTypeRadioGroup } from "./SyncTypeRadioGroup";
import { TenantCollectionList } from "./TenantCollectionList";
import { TestConnectionButton } from "./TestConnectionButton";
import { TokenInput } from "./TokenInput";
import { TransformsSwitch } from "./TransformsSwitch";
import { TurnOffButton } from "./TurnOffButton";
import { UnsyncedDependenciesModal } from "./UnsyncedDependenciesModal";
import { UrlInput } from "./UrlInput";
import {
  getAdvancedDescription,
  getInitialValues,
  getSettingsRequest,
  isSyncableRootCollection,
} from "./utils";

const ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  models: ["collection"],
  "include-library": true,
};

const TENANT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  namespace: "shared-tenant-collection",
  models: ["collection"],
};

type SettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  onSaved?: () => void;
  onCancel?: () => void;
};

export function SettingsForm(props: SettingsFormProps) {
  const isTenantsEnabled = useSetting("use-tenants");
  const isEnabled = useSetting("git-sync-enabled");
  const mode = useSetting("git-sync-mode") ?? "git";
  const hasCustomViz = useHasTokenFeature("custom-viz-available");
  const {
    data: settingsDetails,
    error: settingsDetailsError,
    isLoading: isLoadingSettingsDetails,
  } = useGetAdminSettingsDetailsQuery();
  const {
    data: rootItems,
    error: rootItemsError,
    isLoading: isLoadingRootItems,
  } = useListCollectionItemsQuery(ROOT_COLLECTIONS_REQUEST);
  const {
    data: tenantItems,
    error: tenantItemsError,
    isLoading: isLoadingTenantItems,
  } = useListCollectionItemsQuery(
    isTenantsEnabled ? TENANT_COLLECTIONS_REQUEST : skipToken,
  );
  const {
    data: worktrees,
    error: worktreesError,
    isLoading: isLoadingWorktrees,
  } = useListWorktreesQuery();
  const {
    data: syncedContent,
    error: syncedContentError,
    isLoading: isLoadingSyncedContent,
  } = useGetRemoteSyncHasSyncedContentQuery();
  const {
    data: customVizPlugins,
    error: customVizPluginsError,
    isLoading: isLoadingCustomVizPlugins,
  } = useListAllCustomVizPluginsQuery(
    hasCustomViz && !isEnabled ? undefined : skipToken,
  );
  const isLoading =
    isLoadingSettingsDetails ||
    isLoadingRootItems ||
    isLoadingTenantItems ||
    isLoadingWorktrees ||
    isLoadingSyncedContent ||
    isLoadingCustomVizPlugins;
  const error =
    (settingsDetails === undefined ? settingsDetailsError : undefined) ??
    (rootItems === undefined ? rootItemsError : undefined) ??
    (tenantItems === undefined ? tenantItemsError : undefined) ??
    (worktrees === undefined ? worktreesError : undefined) ??
    (syncedContent === undefined ? syncedContentError : undefined) ??
    (customVizPlugins === undefined ? customVizPluginsError : undefined);

  if (isLoading || error !== undefined) {
    return <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return (
    <LoadedSettingsForm
      {...props}
      mode={mode}
      rootCollections={rootItems?.data ?? []}
      tenantCollections={tenantItems?.data ?? []}
      hasSyncedContent={syncedContent?.has_synced_content ?? false}
      hasBundledCustomViz={(customVizPlugins ?? []).some(
        (plugin) => plugin.bundle_hash != null,
      )}
      hasNonDefaultWorktrees={
        isEnabled === true &&
        (worktrees ?? []).some((worktree) => !worktree.is_default)
      }
    />
  );
}

type LoadedSettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  mode: GitSyncMode;
  rootCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasSyncedContent: boolean;
  hasBundledCustomViz: boolean;
  hasNonDefaultWorktrees: boolean;
  onSaved?: () => void;
  onCancel?: () => void;
};

function LoadedSettingsForm({
  triggeredFrom,
  mode,
  rootCollections,
  tenantCollections,
  hasSyncedContent,
  hasBundledCustomViz,
  hasNonDefaultWorktrees,
  onSaved,
  onCancel,
}: LoadedSettingsFormProps) {
  const settings = useSelector(getSettings);
  const regularCollections = useMemo(
    () => rootCollections.filter(isSyncableRootCollection),
    [rootCollections],
  );
  const collections = useMemo(
    () => [...regularCollections, ...tenantCollections],
    [regularCollections, tenantCollections],
  );
  const initialValues = useMemo(
    () => getInitialValues(settings, collections, { hasBundledCustomViz }),
    [settings, collections, hasBundledCustomViz],
  );
  const [updateSettings, { error: updateError, reset: resetUpdate }] =
    useUpdateRemoteSyncSettingsMutation();
  const [taskId, setTaskId] = useState<RemoteSyncTaskId | null>(null);
  const unsyncedDependencies = isRemoteSyncUnsyncedDependenciesError(
    updateError,
  )
    ? updateError.data.unsynced_dependencies
    : null;

  const [sendToast] = useToast();

  const handleSubmit = async (values: SettingsFormValues) => {
    const request = getSettingsRequest(values, collections, mode);
    const { task_id } = await updateSettings(request).unwrap();
    trackRemoteSyncSettingsChanged({ triggeredFrom });
    if (initialValues.url !== "" && values.branch !== initialValues.branch) {
      trackBranchSwitched({ triggeredFrom: "admin-settings" });
    }
    sendToast({ message: t`Git integration settings saved`, icon: "check" });
    if (task_id != null) {
      setTaskId(task_id);
    } else {
      onSaved?.();
    }
  };

  const handleTaskModalClose = () => {
    setTaskId(null);
    onSaved?.();
  };

  return (
    <>
      <FormProvider
        initialValues={initialValues}
        enableReinitialize
        onSubmit={handleSubmit}
      >
        <>
          {match(triggeredFrom)
            .with("admin-settings", () => (
              <PageFormBody
                mode={mode}
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                hasSyncedContent={hasSyncedContent}
                hasNonDefaultWorktrees={hasNonDefaultWorktrees}
              />
            ))
            .with("data-studio", () => (
              <ModalFormBody
                mode={mode}
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                hasSyncedContent={hasSyncedContent}
                hasNonDefaultWorktrees={hasNonDefaultWorktrees}
                onCancel={onCancel}
              />
            ))
            .exhaustive()}
          {unsyncedDependencies != null && (
            <UnsyncedDependenciesModal
              dependencies={unsyncedDependencies}
              onClose={resetUpdate}
            />
          )}
        </>
      </FormProvider>
      {taskId != null && (
        <SyncTaskModal
          title={t`Pulling changes`}
          taskId={taskId}
          onClose={handleTaskModalClose}
        />
      )}
    </>
  );
}

type PageFormBodyProps = {
  mode: GitSyncMode;
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasSyncedContent: boolean;
  hasNonDefaultWorktrees: boolean;
};

function PageFormBody({
  mode,
  regularCollections,
  tenantCollections,
  hasSyncedContent,
  hasNonDefaultWorktrees,
}: PageFormBodyProps) {
  const { values } = useFormikContext<SettingsFormValues>();
  const autoImportRate = useSetting("git-sync-auto-import-rate");

  return (
    <Form>
      <Stack gap="xl">
        {mode === "git" && (
          <SettingsSection
            title={t`How do you want to sync with git?`}
            titleProps={SETTINGS_CARD_TITLE_PROPS}
            stackProps={SETTINGS_CARD_STACK_PROPS}
          >
            <SyncTypeRadioGroup
              hasSyncedContent={hasSyncedContent}
              hasNonDefaultWorktrees={hasNonDefaultWorktrees}
            />
          </SettingsSection>
        )}
        <SettingsSection
          title={getConnectionTitle(mode)}
          titleProps={SETTINGS_CARD_TITLE_PROPS}
          stackProps={SETTINGS_CARD_STACK_PROPS}
        >
          <ConnectionSection mode={mode} />
        </SettingsSection>
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={getAdvancedDescription(values, autoImportRate, mode)}
        >
          <Stack gap="xl">
            <MarkOfficialSwitch />
            <SyncSection
              mode={mode}
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
            />
            <ActionsSection
              mode={mode}
              hasNonDefaultWorktrees={hasNonDefaultWorktrees}
            />
          </Stack>
        </CollapsibleSettingsSection>
        <FormFooter />
      </Stack>
    </Form>
  );
}

type ModalFormBodyProps = {
  mode: GitSyncMode;
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasSyncedContent: boolean;
  hasNonDefaultWorktrees: boolean;
  onCancel?: () => void;
};

function ModalFormBody({
  mode,
  regularCollections,
  tenantCollections,
  hasSyncedContent,
  hasNonDefaultWorktrees,
  onCancel,
}: ModalFormBodyProps) {
  return (
    <Form>
      <Stack gap="lg">
        {mode === "git" && (
          <SyncTypeRadioGroup
            label={t`How do you want to sync with git?`}
            hasSyncedContent={hasSyncedContent}
            hasNonDefaultWorktrees={hasNonDefaultWorktrees}
          />
        )}
        <ConnectionSection mode={mode} />
        <SyncSection
          mode={mode}
          regularCollections={regularCollections}
          tenantCollections={tenantCollections}
        />
        <FormFooter onCancel={onCancel} />
      </Stack>
    </Form>
  );
}

type ConnectionSectionProps = {
  mode: GitSyncMode;
};

function ConnectionSection({ mode }: ConnectionSectionProps) {
  return (
    <>
      <UrlInput mode={mode} />
      {mode === "git" && <TokenInput />}
      <TestConnectionButton />
    </>
  );
}

function getConnectionTitle(mode: GitSyncMode): string {
  return match(mode)
    .with("git", () => t`Connect to a repository`)
    .with("folder", () => t`Connect to a folder`)
    .exhaustive();
}

type SyncSectionProps = {
  mode: GitSyncMode;
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
};

function SyncSection({
  mode,
  regularCollections,
  tenantCollections,
}: SyncSectionProps) {
  const { values } = useFormikContext<SettingsFormValues>();

  return (
    <>
      {mode === "git" && <BranchInput />}
      {match(values.type)
        .with("read-write", () => (
          <>
            <ProtectMainBranchSwitch />
            {!values.protectMainBranch && (
              <CollectionsSection
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
              />
            )}
          </>
        ))
        .with("read-only", () => <AutoImportSwitch mode={mode} />)
        .exhaustive()}
    </>
  );
}

type CollectionsSectionProps = {
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
};

function CollectionsSection({
  regularCollections,
  tenantCollections,
}: CollectionsSectionProps) {
  const isTenantsEnabled = useSetting("use-tenants");
  const hasCustomViz = useHasTokenFeature("custom-viz-available");
  const library = regularCollections.find(({ type }) => type === "library");
  const mainCollections = regularCollections.filter(
    ({ type }) => type !== "library",
  );

  return (
    <>
      {library && <LibrarySwitch library={library} />}
      <TransformsSwitch />
      {hasCustomViz && <CustomVizSwitch />}
      <MainCollectionList collections={mainCollections} />
      {isTenantsEnabled && (
        <TenantCollectionList collections={tenantCollections} />
      )}
    </>
  );
}

type ActionsSectionProps = {
  mode: GitSyncMode;
  hasNonDefaultWorktrees: boolean;
};

function ActionsSection({ mode, hasNonDefaultWorktrees }: ActionsSectionProps) {
  const isEnabled = useSetting("git-sync-enabled");
  const isReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  if (!isEnabled) {
    return null;
  }

  return (
    <>
      <Divider />
      {isReadOnly && (
        <>
          <ActionRow
            title={t`Pull changes now`}
            description={getPullChangesDescription(mode)}
            action={<PullChangesButton />}
          />
          {mode === "git" && <Divider />}
        </>
      )}
      {mode === "git" && (
        <ActionRow
          title={t`Turn off git integration`}
          description={t`Content stays on this instance, but it won't sync with the repository any more.`}
          action={
            <TurnOffButton hasNonDefaultWorktrees={hasNonDefaultWorktrees} />
          }
        />
      )}
    </>
  );
}

function getPullChangesDescription(mode: GitSyncMode): string {
  return match(mode)
    .with(
      "git",
      () =>
        t`Get the latest content from the branch without waiting for the next automatic pull.`,
    )
    .with(
      "folder",
      () =>
        t`Get the latest content from the folder without waiting for the next automatic pull.`,
    )
    .exhaustive();
}

type ActionRowProps = {
  title: string;
  description: string;
  action: ReactNode;
};

function ActionRow({ title, description, action }: ActionRowProps) {
  return (
    <Group justify="space-between" wrap="nowrap" gap="lg">
      <Stack gap="xs">
        <Text fw="bold">{title}</Text>
        <Text c="text-secondary" size="sm">
          {description}
        </Text>
      </Stack>
      {action}
    </Group>
  );
}

type FormFooterProps = {
  onCancel?: () => void;
};

function FormFooter({ onCancel }: FormFooterProps) {
  const { values, dirty } = useFormikContext<SettingsFormValues>();
  const isEnabled = useSetting("git-sync-enabled");

  return (
    <>
      <FormErrorMessage />
      <Group justify="flex-end" gap="sm">
        {onCancel && (
          <Button variant="subtle" onClick={onCancel}>{t`Cancel`}</Button>
        )}
        <FormSubmitButton
          label={isEnabled ? t`Save changes` : t`Set up git integration`}
          variant="filled"
          disabled={!dirty || values.url.length === 0}
        />
      </Group>
    </>
  );
}
