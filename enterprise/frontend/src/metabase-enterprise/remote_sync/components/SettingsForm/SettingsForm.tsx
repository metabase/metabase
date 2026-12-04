import { useFormikContext } from "formik";
import type { ReactNode } from "react";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import { useToast } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { useUserContentSettingVisible } from "metabase/nav/prototype/use-user-content-setting-visible";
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
import {
  Button,
  Divider,
  Group,
  Loader,
  Radio,
  Stack,
  Switch,
  Text,
} from "metabase/ui";
import {
  useCreateLibraryMutation,
  useGetLibraryCollectionQuery,
  useGetRemoteSyncIsDirtyQuery,
  useListWorktreesQuery,
  useUpdateRemoteSyncSettingsMutation,
} from "metabase-enterprise/api";
import type {
  CollectionItem,
  GetLibraryCollectionResponse,
  ListCollectionItemsRequest,
  RemoteSyncTaskId,
} from "metabase-types/api";
import { isRemoteSyncUnsyncedDependenciesError } from "metabase-types/guards";

import {
  trackBranchSwitched,
  trackRemoteSyncSettingsChanged,
} from "../../analytics";
import { getIsRemoteSyncReadOnly } from "../../selectors";
import type { SettingsFormValues } from "../../types";
import { SyncTaskModal } from "../SyncTaskModal";

import { AutoImportSwitch } from "./AutoImportSwitch";
import { BranchInput } from "./BranchInput";
import { MainCollectionList } from "./MainCollectionList";
import { OfficialCollectionsMigration } from "./OfficialCollectionsMigration/OfficialCollectionsMigration";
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

type SettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  onSaved?: () => void;
  onCancel?: () => void;
};

export function SettingsForm(props: SettingsFormProps) {
  const isTenantsEnabled = useSetting("use-tenants");
  const isEnabled = useSetting("remote-sync-enabled");
  const savedType = useSetting("remote-sync-type");
  const { isLoading: isLoadingSettings } = useGetAdminSettingsDetailsQuery();
  const { data: library, isLoading: isLoadingLibrary } =
    useGetLibraryCollectionQuery();
  const { data: dirtyState, isLoading: isLoadingDirtyState } =
    useGetRemoteSyncIsDirtyQuery();
  const { data: rootItems, isLoading: isLoadingRootItems } =
    useListCollectionItemsQuery(ROOT_COLLECTIONS_REQUEST);
  const { data: tenantItems, isLoading: isLoadingTenantItems } =
    useListCollectionItemsQuery(
      isTenantsEnabled ? TENANT_COLLECTIONS_REQUEST : skipToken,
    );
  const { data: worktrees = [], isLoading: isLoadingWorktrees } =
    useListWorktreesQuery();

  if (
    isLoadingSettings ||
    isLoadingLibrary ||
    isLoadingDirtyState ||
    isLoadingRootItems ||
    isLoadingTenantItems ||
    isLoadingWorktrees
  ) {
    return <Loader />;
  }

  return (
    <LoadedSettingsForm
      {...props}
      library={library}
      hasUnpushedChanges={
        savedType === "read-write" && dirtyState?.is_dirty !== false
      }
      rootCollections={rootItems?.data ?? []}
      tenantCollections={tenantItems?.data ?? []}
      hasNonDefaultWorktrees={isEnabled === true && worktrees.length > 0}
    />
  );
}

type LoadedSettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  library: GetLibraryCollectionResponse | undefined;
  rootCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
  onSaved?: () => void;
  onCancel?: () => void;
};

function LoadedSettingsForm({
  triggeredFrom,
  library,
  rootCollections,
  tenantCollections,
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
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                hasNonDefaultWorktrees={hasNonDefaultWorktrees}
                hasUnpushedChanges={hasUnpushedChanges}
              />
            ))
            .with("data-studio", () => (
              <ModalFormBody
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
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
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
};

function PageFormBody({
  regularCollections,
  tenantCollections,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
}: PageFormBodyProps) {
  const { values } = useFormikContext<SettingsFormValues>();
  const autoImportRate = useSetting("remote-sync-auto-import-rate");

  return (
    <Form>
      <Stack gap="xl">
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
        {/* PROTOTYPE: hidden unless turned on in the prototype controls. */}
        <UserContentSection />
        <SettingsSection
          title={t`Connect to a repository`}
          titleProps={SETTINGS_CARD_TITLE_PROPS}
          stackProps={SETTINGS_CARD_STACK_PROPS}
        >
          <ConnectionSection />
        </SettingsSection>
        {/* PROTOTYPE: only when the instance still has Official collections. */}
        <OfficialCollectionsMigration />
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={getAdvancedDescription(values, autoImportRate)}
        >
          <Stack gap="xl">
            <SyncSection
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
            />
            <ActionsSection hasNonDefaultWorktrees={hasNonDefaultWorktrees} />
          </Stack>
        </CollapsibleSettingsSection>
        <FormFooter />
      </Stack>
    </Form>
  );
}

type ModalFormBodyProps = {
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
  onCancel?: () => void;
};

function ModalFormBody({
  regularCollections,
  tenantCollections,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
  onCancel,
}: ModalFormBodyProps) {
  return (
    <Form>
      <Stack gap="lg">
        <SyncTypeRadioGroup
          label={t`How do you want to sync with git?`}
          hasNonDefaultWorktrees={hasNonDefaultWorktrees}
          hasUnpushedChanges={hasUnpushedChanges}
        />
        <ConnectionSection />
        <SyncSection
          regularCollections={regularCollections}
          tenantCollections={tenantCollections}
        />
        <FormFooter onCancel={onCancel} />
      </Stack>
    </Form>
  );
}

function ConnectionSection() {
  return (
    <>
      <UrlInput />
      <TokenInput />
      <TestConnectionButton />
    </>
  );
}

type SyncSectionProps = {
  regularCollections: CollectionItem[];
  tenantCollections: CollectionItem[];
};

function SyncSection({
  regularCollections,
  tenantCollections,
}: SyncSectionProps) {
  const { values } = useFormikContext<SettingsFormValues>();

  return (
    <>
      <BranchInput />
      {match(values.type)
        .with("read-write", () => (
          <>
            <CollectionsSection
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
            />
            {/* PROTOTYPE: only with git-backed version control. */}
            <BranchProtectionSwitch />
          </>
        ))
        .with("read-only", () => <AutoImportSwitch />)
        .exhaustive()}
    </>
  );
}

// PROTOTYPE: mocked. With git worktrees, version control can protect the
// main branch. There's no setting for this yet, so it isn't saved.
function BranchProtectionSwitch() {
  const [isMainBranchProtected, setIsMainBranchProtected] = useState(true);

  return (
    <Switch
      label={t`Protect the main branch`}
      description={t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`}
      checked={isMainBranchProtected}
      onChange={(event) =>
        setIsMainBranchProtected(event.currentTarget.checked)
      }
    />
  );
}

// PROTOTYPE: mocked. There's no setting for this yet, so it isn't saved.
// Hidden unless turned on in the prototype controls.
function UserContentSection() {
  const [userContentAccess, setUserContentAccess] = useState("allowed");
  const { isVisible } = useUserContentSettingVisible();

  if (!isVisible) {
    return null;
  }

  return (
    <SettingsSection
      title={t`Also allow user-generated content?`}
      titleProps={SETTINGS_CARD_TITLE_PROPS}
      stackProps={SETTINGS_CARD_STACK_PROPS}
    >
      <Radio.Group
        value={userContentAccess}
        onChange={setUserContentAccess}
        aria-label={t`Also allow user-generated content?`}
      >
        <Stack gap="md">
          <Radio
            value="allowed"
            label={t`Yes`}
            description={t`Content from your git repo will coexist with user-generated content, which will appear in a separate section of the nav.`}
          />
          <Radio
            value="blocked"
            label={t`No`}
            description={t`Only content from the synced repository will appear. Users won’t be able to save dashboards, documents, or reports. Existing user generated content will be hidden, not deleted.`}
          />
        </Stack>
      </Radio.Group>
    </SettingsSection>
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

  return (
    <>
      <MainCollectionList collections={regularCollections} />
      {isTenantsEnabled && (
        <TenantCollectionList collections={tenantCollections} />
      )}
    </>
  );
}

type ActionsSectionProps = {
  hasNonDefaultWorktrees: boolean;
};

function ActionsSection({ hasNonDefaultWorktrees }: ActionsSectionProps) {
  const isEnabled = useSetting("remote-sync-enabled");
  const isReadOnly = useSelector(getIsRemoteSyncReadOnly);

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
            description={t`Get the latest content from the branch without waiting for the next automatic pull.`}
            action={<PullChangesButton />}
          />
          <Divider />
        </>
      )}
      <ActionRow
        title={t`Turn off git integration`}
        description={t`Content stays on this instance, but it won't sync with the repository any more.`}
        action={
          <TurnOffButton hasNonDefaultWorktrees={hasNonDefaultWorktrees} />
        }
      />
    </>
  );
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
  const isEnabled = useSetting("remote-sync-enabled");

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
