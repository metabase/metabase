import { useFormikContext } from "formik";
import type { ReactNode } from "react";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import {
  skipToken,
  useListCollectionItemsQuery,
  useListCollectionsQuery,
} from "metabase/api";
import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useToast } from "metabase/common/hooks";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { PLUGIN_OFFICIAL_COLLECTIONS } from "metabase/plugins";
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
  useCreateLibraryMutation,
  useGetLibraryCollectionQuery,
  useGetRemoteSyncIsDirtyQuery,
  useListWorktreesQuery,
  useUpdateRemoteSyncSettingsMutation,
} from "metabase-enterprise/api";
import type {
  Collection,
  CollectionItem,
  GetLibraryCollectionResponse,
  GitSyncMode,
  ListCollectionItemsRequest,
  ListCollectionsRequest,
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
import { MainCollectionList } from "./MainCollectionList";
import { OfficialCollectionsWarning } from "./OfficialCollectionsWarning";
import { ProtectMainBranchSwitch } from "./ProtectMainBranchSwitch";
import { PullChangesButton } from "./PullChangesButton";
import { SyncTypeRadioGroup } from "./SyncTypeRadioGroup";
import { TenantCollectionList } from "./TenantCollectionList";
import { TestConnectionButton } from "./TestConnectionButton";
import { TokenInput } from "./TokenInput";
import { TurnOffButton } from "./TurnOffButton";
import { UnsyncedDependenciesModal } from "./UnsyncedDependenciesModal";
import { UrlInput } from "./UrlInput";
import {
  getAdvancedDescription,
  getInitialValues,
  getOfficialCollectionIds,
  getSettingsRequest,
  isLibraryCreated,
  isSyncableRootCollection,
} from "./utils";

const ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  models: ["collection"],
};

const TENANT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  namespace: "shared-tenant-collection",
  models: ["collection"],
};

const OFFICIAL_COLLECTIONS_REQUEST: ListCollectionsRequest = {
  "authority-level": OFFICIAL_COLLECTION.type,
};

const OFFICIAL_TENANT_COLLECTIONS_REQUEST: ListCollectionsRequest = {
  "authority-level": OFFICIAL_COLLECTION.type,
  namespace: "shared-tenant-collection",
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
  const {
    data: settingsDetails,
    error: settingsDetailsError,
    isLoading: isLoadingSettingsDetails,
  } = useGetAdminSettingsDetailsQuery();
  const {
    data: library,
    error: libraryError,
    isLoading: isLoadingLibrary,
  } = useGetLibraryCollectionQuery();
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
    data: dirtyState,
    error: dirtyStateError,
    isLoading: isLoadingDirtyState,
  } = useGetRemoteSyncIsDirtyQuery();
  const shouldLoadOfficialCollections =
    props.triggeredFrom === "admin-settings" &&
    mode === "git" &&
    PLUGIN_OFFICIAL_COLLECTIONS.isEnabled;
  const {
    data: officialCollections,
    error: officialCollectionsError,
    isLoading: isLoadingOfficialCollections,
  } = useListCollectionsQuery(
    shouldLoadOfficialCollections ? OFFICIAL_COLLECTIONS_REQUEST : skipToken,
  );
  const {
    data: officialTenantCollections,
    error: officialTenantCollectionsError,
    isLoading: isLoadingOfficialTenantCollections,
  } = useListCollectionsQuery(
    shouldLoadOfficialCollections && isTenantsEnabled
      ? OFFICIAL_TENANT_COLLECTIONS_REQUEST
      : skipToken,
  );
  const isLoading =
    isLoadingSettingsDetails ||
    isLoadingLibrary ||
    isLoadingRootItems ||
    isLoadingTenantItems ||
    isLoadingWorktrees ||
    isLoadingDirtyState ||
    isLoadingOfficialCollections ||
    isLoadingOfficialTenantCollections;
  const error =
    (settingsDetails === undefined ? settingsDetailsError : undefined) ??
    (library === undefined ? libraryError : undefined) ??
    (rootItems === undefined ? rootItemsError : undefined) ??
    (tenantItems === undefined ? tenantItemsError : undefined) ??
    (worktrees === undefined ? worktreesError : undefined) ??
    (dirtyState === undefined ? dirtyStateError : undefined) ??
    (officialCollections === undefined
      ? officialCollectionsError
      : undefined) ??
    (officialTenantCollections === undefined
      ? officialTenantCollectionsError
      : undefined);

  if (isLoading || error !== undefined) {
    return <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return (
    <LoadedSettingsForm
      {...props}
      mode={mode}
      library={library}
      rootCollections={rootItems?.data ?? []}
      tenantCollections={tenantItems?.data ?? []}
      officialCollections={officialCollections ?? []}
      officialTenantCollections={officialTenantCollections ?? []}
      hasNonDefaultWorktrees={
        isEnabled === true &&
        (worktrees ?? []).some((worktree) => !worktree.is_default)
      }
      hasUnpushedChanges={dirtyState?.is_dirty === true}
    />
  );
}

type LoadedSettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  mode: GitSyncMode;
  library: GetLibraryCollectionResponse | undefined;
  rootCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  officialCollections: Collection[];
  officialTenantCollections: Collection[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
  onSaved?: () => void;
  onCancel?: () => void;
};

function LoadedSettingsForm({
  triggeredFrom,
  mode,
  library,
  rootCollections,
  tenantCollections,
  officialCollections,
  officialTenantCollections,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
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
    () => getInitialValues(settings, collections),
    [settings, collections],
  );
  const [updateSettings, { error: updateError, reset: resetUpdate }] =
    useUpdateRemoteSyncSettingsMutation();
  const [createLibrary] = useCreateLibraryMutation();
  const [taskId, setTaskId] = useState<RemoteSyncTaskId | null>(null);
  const unsyncedDependencies = isRemoteSyncUnsyncedDependenciesError(
    updateError,
  )
    ? updateError.data.unsynced_dependencies
    : null;

  const [sendToast] = useToast();

  const getLibrary = async (values: SettingsFormValues) => {
    if (isLibraryCreated(library) || values.type === "read-only") {
      return library;
    }
    return createLibrary().unwrap();
  };

  const handleSubmit = async (values: SettingsFormValues) => {
    const request = getSettingsRequest(
      values,
      collections,
      await getLibrary(values),
      mode,
    );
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
                officialCollections={officialCollections}
                officialTenantCollections={officialTenantCollections}
                hasNonDefaultWorktrees={hasNonDefaultWorktrees}
                hasUnpushedChanges={hasUnpushedChanges}
              />
            ))
            .with("data-studio", () => (
              <ModalFormBody
                mode={mode}
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                officialCollections={officialCollections}
                officialTenantCollections={officialTenantCollections}
                hasNonDefaultWorktrees={hasNonDefaultWorktrees}
                hasUnpushedChanges={hasUnpushedChanges}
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
  officialCollections: Collection[];
  officialTenantCollections: Collection[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
};

function PageFormBody({
  mode,
  regularCollections,
  tenantCollections,
  officialCollections,
  officialTenantCollections,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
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
              hasNonDefaultWorktrees={hasNonDefaultWorktrees}
              hasUnpushedChanges={hasUnpushedChanges}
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
        {mode === "git" && (
          <OfficialCollectionsWarning
            collections={officialCollections}
            tenantCollections={officialTenantCollections}
          />
        )}
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={getAdvancedDescription(values, autoImportRate, mode)}
        >
          <Stack gap="xl">
            <SyncSection
              mode={mode}
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
              officialCollections={officialCollections}
              officialTenantCollections={officialTenantCollections}
              hasUnpushedChanges={hasUnpushedChanges}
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
  officialCollections: Collection[];
  officialTenantCollections: Collection[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
  onCancel?: () => void;
};

function ModalFormBody({
  mode,
  regularCollections,
  tenantCollections,
  officialCollections,
  officialTenantCollections,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
  onCancel,
}: ModalFormBodyProps) {
  return (
    <Form>
      <Stack gap="lg">
        {mode === "git" && (
          <SyncTypeRadioGroup
            label={t`How do you want to sync with git?`}
            hasNonDefaultWorktrees={hasNonDefaultWorktrees}
            hasUnpushedChanges={hasUnpushedChanges}
          />
        )}
        <ConnectionSection mode={mode} />
        <SyncSection
          mode={mode}
          regularCollections={regularCollections}
          tenantCollections={tenantCollections}
          officialCollections={officialCollections}
          officialTenantCollections={officialTenantCollections}
          hasUnpushedChanges={hasUnpushedChanges}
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
    .with("file-system", () => t`Connect to a folder`)
    .exhaustive();
}

type SyncSectionProps = {
  mode: GitSyncMode;
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  officialCollections: Collection[];
  officialTenantCollections: Collection[];
  hasUnpushedChanges: boolean;
};

function SyncSection({
  mode,
  regularCollections,
  tenantCollections,
  officialCollections,
  officialTenantCollections,
  hasUnpushedChanges,
}: SyncSectionProps) {
  const { values } = useFormikContext<SettingsFormValues>();

  return (
    <>
      {mode === "git" && <BranchInput />}
      {match(values.type)
        .with("read-write", () => (
          <>
            <ProtectMainBranchSwitch hasUnpushedChanges={hasUnpushedChanges} />
            {!values.protectMainBranch && (
              <CollectionsSection
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                officialCollections={officialCollections}
                officialTenantCollections={officialTenantCollections}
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
  officialCollections: Collection[];
  officialTenantCollections: Collection[];
};

function CollectionsSection({
  regularCollections,
  tenantCollections,
  officialCollections,
  officialTenantCollections,
}: CollectionsSectionProps) {
  const isTenantsEnabled = useSetting("use-tenants");
  const officialCollectionIds = useMemo(
    () =>
      getOfficialCollectionIds([
        ...officialCollections,
        ...officialTenantCollections,
      ]),
    [officialCollections, officialTenantCollections],
  );

  return (
    <>
      <MainCollectionList
        collections={regularCollections}
        officialCollectionIds={officialCollectionIds}
      />
      {isTenantsEnabled && (
        <TenantCollectionList
          collections={tenantCollections}
          officialCollectionIds={officialCollectionIds}
        />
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
      "file-system",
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
