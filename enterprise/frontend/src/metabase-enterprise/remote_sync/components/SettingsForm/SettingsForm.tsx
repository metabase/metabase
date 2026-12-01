import { useFormikContext } from "formik";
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
import { Button, Group, Loader, Stack } from "metabase/ui";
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
import { MainCollectionsField } from "./MainCollectionsField";
import { ProtectMainBranchSwitch } from "./ProtectMainBranchSwitch";
import { SyncActions } from "./SyncActions";
import { TenantCollectionsField } from "./TenantCollectionsField";
import { TestConnectionButton } from "./TestConnectionButton";
import { TokenInput } from "./TokenInput";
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
      <SyncTaskModal
        title={t`Pulling changes`}
        taskId={taskId}
        onClose={handleTaskModalClose}
      />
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
          <UrlInput />
          <TokenInput />
          <TestConnectionButton />
        </SettingsSection>
        <CollapsibleSettingsSection
          title={t`Advanced`}
          description={t`By default, this instance will regularly auto-sync with the main branch in git.`}
        >
          <Stack gap="xl">
            <BranchInput />
            <ProtectMainBranchSwitch />
            <SyncTypeFields
              regularCollections={regularCollections}
              tenantCollections={tenantCollections}
            />
            <SyncActions />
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
        <UrlInput />
        <TokenInput />
        <TestConnectionButton />
        <BranchInput />
        <ProtectMainBranchSwitch />
        <SyncTypeFields
          regularCollections={regularCollections}
          tenantCollections={tenantCollections}
        />
        <FormFooter onCancel={onCancel} />
      </Stack>
    </Form>
  );
}

type SyncTypeFieldsProps = {
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
};

function SyncTypeFields({
  regularCollections,
  tenantCollections,
}: SyncTypeFieldsProps) {
  const { values } = useFormikContext<SettingsFormValues>();
  const isTenantsEnabled = useSetting("use-tenants");

  return match(values.type)
    .with("read-write", () => (
      <>
        <MainCollectionsField collections={regularCollections} />
        {isTenantsEnabled && (
          <TenantCollectionsField collections={tenantCollections} />
        )}
      </>
    ))
    .with("read-only", () => <AutoImportSwitch />)
    .exhaustive();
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
