import { useField } from "formik";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { useSetting } from "metabase/settings";
import { Input, Switch } from "metabase/ui";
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

  return (
    <Input.Wrapper
      id={PROTECT_MAIN_BRANCH_ID}
      label={t`Protect the main branch`}
      description={
        hasUnpushedChanges
          ? t`Push your changes first: protecting the main branch discards changes that aren't pushed yet.`
          : t`Changes are made on separate branches in their own worktrees, and only reach the main branch through a reviewed pull request.`
      }
    >
      <Switch
        id={PROTECT_MAIN_BRANCH_ID}
        label={isProtected ? t`Enabled` : t`Disabled`}
        checked={isProtected}
        disabled={isProtectionBlocked}
        onChange={(event) =>
          setType(event.currentTarget.checked ? "read-only" : "read-write")
        }
      />
    </Input.Wrapper>
  );
}
