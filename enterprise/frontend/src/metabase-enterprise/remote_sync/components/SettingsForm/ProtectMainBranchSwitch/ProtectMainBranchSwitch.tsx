import { useField } from "formik";
import { useEffect } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { useSetting } from "metabase/settings";
import { Stack, Switch, Text } from "metabase/ui";
import { useGetRemoteSyncIsDirtyQuery } from "metabase-enterprise/api";
import type { RemoteSyncType } from "metabase-types/api";

const PROTECT_MAIN_BRANCH_ID = "remote-sync-protect-main-branch";

export function ProtectMainBranchSwitch() {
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
