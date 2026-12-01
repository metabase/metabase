import { useField, useFormikContext } from "formik";
import { useEffect } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { FormSwitch, FormTextInput } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Stack, Switch, Text } from "metabase/ui";
import { useGetRemoteSyncIsDirtyQuery } from "metabase-enterprise/api";
import type { RemoteSyncType } from "metabase-types/api";

import type { SettingsFormValues, SyncableCollection } from "../../../types";
import { CollectionsField } from "../CollectionsField";

const PROTECT_MAIN_BRANCH_ID = "remote-sync-protect-main-branch";

type SyncFieldsProps = {
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
};

export function SyncFields({
  regularCollections,
  tenantCollections,
}: SyncFieldsProps) {
  return (
    <Stack gap="xl">
      <FormTextInput
        name="branch"
        label={t`Branch`}
        description={t`Leave empty to use the repository's default branch.`}
      />
      <ProtectMainBranchField />
      <SyncTypeFields
        regularCollections={regularCollections}
        tenantCollections={tenantCollections}
      />
    </Stack>
  );
}

function ProtectMainBranchField() {
  const [{ value: type }, , { setValue: setType }] =
    useField<RemoteSyncType>("type");
  const isEnabled = useSetting("remote-sync-enabled");
  const savedType = useSetting("remote-sync-type");
  const isDirtyChecked = isEnabled === true && savedType === "read-write";
  const { data: dirtyState } = useGetRemoteSyncIsDirtyQuery(
    isDirtyChecked ? undefined : skipToken,
  );
  const hasUnpushedChanges = dirtyState?.is_dirty === true;
  const isProtectionBlocked = isDirtyChecked && dirtyState?.is_dirty !== false;
  const isProtected = type === "read-only";

  useEffect(() => {
    if (isProtectionBlocked && isProtected) {
      setType("read-write");
    }
  }, [isProtectionBlocked, isProtected, setType]);

  return (
    <Stack gap="sm">
      <Stack gap="xs">
        <Text component="label" htmlFor={PROTECT_MAIN_BRANCH_ID} fw="bold">
          {t`Protect the main branch`}
        </Text>
        <Text c="text-secondary" size="sm">
          {hasUnpushedChanges
            ? t`Push your changes first: protecting the main branch discards changes that aren't pushed yet.`
            : t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`}
        </Text>
      </Stack>
      <Switch
        id={PROTECT_MAIN_BRANCH_ID}
        label={isProtected ? t`Enabled` : t`Disabled`}
        checked={isProtected}
        disabled={isProtectionBlocked}
        onChange={(event) =>
          setType(event.currentTarget.checked ? "read-only" : "read-write")
        }
      />
    </Stack>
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

  return match(values.type)
    .with("read-write", () => (
      <CollectionsFields
        regularCollections={regularCollections}
        tenantCollections={tenantCollections}
      />
    ))
    .with("read-only", () => (
      <FormSwitch name="autoImport" label={t`Pull changes automatically`} />
    ))
    .exhaustive();
}

type CollectionsFieldsProps = {
  regularCollections: SyncableCollection[];
  tenantCollections: SyncableCollection[];
};

function CollectionsFields({
  regularCollections,
  tenantCollections,
}: CollectionsFieldsProps) {
  const isTenantsEnabled = useSetting("use-tenants");

  return (
    <>
      <CollectionsField
        title={t`Collections to sync`}
        description={t`Library and transforms always sync.`}
        emptyMessage={t`There are no top-level collections yet.`}
        collections={regularCollections}
      />
      {isTenantsEnabled && (
        <CollectionsField
          title={t`Shared tenant collections to sync`}
          emptyMessage={t`There are no shared tenant collections yet.`}
          collections={tenantCollections}
        />
      )}
    </>
  );
}
