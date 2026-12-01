import { useFormikContext } from "formik";
import type { ReactNode } from "react";
import { useMemo, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { useGetAdminSettingsDetailsQuery, useSetting } from "metabase/settings";
import {
  CollapsibleSettingsSection,
  SETTINGS_CARD_STACK_PROPS,
  SETTINGS_CARD_TITLE_PROPS,
  SettingsSection,
} from "metabase/settings-components";
import { Button, Divider, Group, Loader, Stack, Text } from "metabase/ui";
import {
  useCreateLibraryMutation,
  useUpdateRemoteSyncSettingsMutation,
} from "metabase-enterprise/api";
import type {
  RegularCollectionId,
  RemoteSyncItem,
  RemoteSyncTaskId,
} from "metabase-types/api";
import { isRemoteSyncUnsyncedDependenciesError } from "metabase-types/guards";

import {
  trackBranchSwitched,
  trackRemoteSyncSettingsChanged,
} from "../../analytics";
import type { SettingsFormValues, SyncableCollection } from "../../types";
import { SyncTaskModal } from "../SyncTaskModal";

import { AutoImportSwitch } from "./AutoImportSwitch";
import { BranchInput } from "./BranchInput";
import { MainCollectionList } from "./MainCollectionList";
import { ProtectMainBranchSwitch } from "./ProtectMainBranchSwitch";
import { PullChangesButton } from "./PullChangesButton";
import { TenantCollectionList } from "./TenantCollectionList";
import { TestConnectionButton } from "./TestConnectionButton";
import { TokenInput } from "./TokenInput";
import { TurnOffButton } from "./TurnOffButton";
import { UnsyncedDependenciesModal } from "./UnsyncedDependenciesModal";
import { UrlInput } from "./UrlInput";
import {
  type SyncableCollections,
  useSettingsFormValues,
  useSyncableCollections,
} from "./hooks";
import { getSettingsRequest } from "./utils";

type SettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  onSaved?: () => void;
  onCancel?: () => void;
};

export function SettingsForm(props: SettingsFormProps) {
  const { isLoading: isLoadingSettings } = useGetAdminSettingsDetailsQuery();
  const syncableCollections = useSyncableCollections();

  if (isLoadingSettings || syncableCollections.isLoading) {
    return <Loader />;
  }

  return (
    <LoadedSettingsForm {...props} syncableCollections={syncableCollections} />
  );
}

type LoadedSettingsFormProps = {
  triggeredFrom: "admin-settings" | "data-studio";
  syncableCollections: SyncableCollections;
  onSaved?: () => void;
  onCancel?: () => void;
};

function LoadedSettingsForm({
  triggeredFrom,
  syncableCollections: { library, regularCollections, tenantCollections },
  onSaved,
  onCancel,
}: LoadedSettingsFormProps) {
  const collections = useMemo(
    () => [...regularCollections, ...tenantCollections],
    [regularCollections, tenantCollections],
  );
  const initialValues = useSettingsFormValues(collections);
  const [updateSettings] = useUpdateRemoteSyncSettingsMutation();
  const [createLibrary] = useCreateLibraryMutation();
  const [taskId, setTaskId] = useState<RemoteSyncTaskId | null>(null);
  const [unsyncedDependencies, setUnsyncedDependencies] = useState<
    RemoteSyncItem[] | null
  >(null);

  const getLibraryChange = async (): Promise<
    Record<RegularCollectionId, boolean>
  > => {
    if (library) {
      return library.isRemoteSynced ? {} : { [library.id]: true };
    }
    const created = await createLibrary().unwrap();
    return typeof created.id === "number" ? { [created.id]: true } : {};
  };
  const [sendToast] = useToast();

  const handleSubmit = async (values: SettingsFormValues) => {
    const changedCollections = Object.fromEntries(
      collections
        .filter(
          (collection) =>
            (values.collections[collection.id] ?? false) !==
            collection.isRemoteSynced,
        )
        .map((collection) => [
          collection.id,
          values.collections[collection.id] ?? false,
        ]),
    );
    const isReadWrite = values.type === "read-write";
    const libraryChange = isReadWrite ? await getLibraryChange() : {};
    setUnsyncedDependencies(null);
    const { task_id } = await updateSettings({
      ...getSettingsRequest(
        values,
        isReadWrite ? { ...changedCollections, ...libraryChange } : null,
      ),
    })
      .unwrap()
      .catch((error: unknown) => {
        if (isRemoteSyncUnsyncedDependenciesError(error)) {
          setUnsyncedDependencies(error.data.unsynced_dependencies);
        }
        throw error;
      });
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
              />
            ))
            .with("data-studio", () => (
              <ModalFormBody
                regularCollections={regularCollections}
                tenantCollections={tenantCollections}
                onCancel={onCancel}
              />
            ))
            .exhaustive()}
          {unsyncedDependencies != null && (
            <UnsyncedDependenciesModal
              dependencies={unsyncedDependencies}
              onClose={() => setUnsyncedDependencies(null)}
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
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
};

function PageFormBody({
  regularCollections,
  tenantCollections,
}: PageFormBodyProps) {
  return (
    <Form>
      <Stack gap="xl">
        <SettingsSection
          title={t`Connect to a repository`}
          titleProps={SETTINGS_CARD_TITLE_PROPS}
          stackProps={SETTINGS_CARD_STACK_PROPS}
        >
          <ConnectionSection />
        </SettingsSection>
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={t`By default, this instance will regularly auto-sync with the main branch in git.`}
        >
          <Stack gap="xl">
            <SyncSection
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
            />
            <ActionsSection />
          </Stack>
        </CollapsibleSettingsSection>
        <FormFooter />
      </Stack>
    </Form>
  );
}

type ModalFormBodyProps = {
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
  onCancel?: () => void;
};

function ModalFormBody({
  regularCollections,
  tenantCollections,
  onCancel,
}: ModalFormBodyProps) {
  return (
    <Form>
      <Stack gap="lg">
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
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
};

function SyncSection({
  regularCollections,
  tenantCollections,
}: SyncSectionProps) {
  const { values } = useFormikContext<SettingsFormValues>();

  return (
    <>
      <BranchInput />
      <ProtectMainBranchSwitch />
      {match(values.type)
        .with("read-write", () => (
          <CollectionsSection
            regularCollections={regularCollections}
            tenantCollections={tenantCollections}
          />
        ))
        .with("read-only", () => <AutoImportSwitch />)
        .exhaustive()}
    </>
  );
}

type CollectionsSectionProps = {
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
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

function ActionsSection() {
  const isEnabled = useSetting("remote-sync-enabled");
  const syncType = useSetting("remote-sync-type");

  if (!isEnabled) {
    return null;
  }

  return (
    <>
      <Divider />
      {syncType === "read-only" && (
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
        action={<TurnOffButton />}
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
