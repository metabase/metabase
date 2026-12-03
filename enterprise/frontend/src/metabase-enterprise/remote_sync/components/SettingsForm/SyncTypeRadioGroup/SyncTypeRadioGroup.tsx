import { t } from "ttag";

import { FormRadioGroup } from "metabase/forms";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Radio, Stack } from "metabase/ui";

type SyncTypeRadioGroupProps = {
  label?: string;
  hasNonDefaultWorktrees: boolean;
  hasUnpushedChanges: boolean;
};

export function SyncTypeRadioGroup({
  label,
  hasNonDefaultWorktrees,
  hasUnpushedChanges,
}: SyncTypeRadioGroupProps) {
  const applicationName = useSelector(getApplicationName);

  return (
    <FormRadioGroup name="type" label={label}>
      <Stack gap="md">
        <Radio
          value="read-only"
          label={t`Publish from Git`}
          description={getReadOnlyDescription(
            applicationName,
            hasNonDefaultWorktrees,
            hasUnpushedChanges,
          )}
          disabled={hasNonDefaultWorktrees || hasUnpushedChanges}
        />
        <Radio
          value="read-write"
          label={t`Use git-backed version control`}
          description={t`${applicationName} acts as a git client, allowing both pushing and pulling to the git repo.`}
        />
      </Stack>
    </FormRadioGroup>
  );
}

function getReadOnlyDescription(
  applicationName: string,
  hasNonDefaultWorktrees: boolean,
  hasUnpushedChanges: boolean,
): string {
  if (hasNonDefaultWorktrees) {
    return t`Delete the worktrees first: only git-backed version control can work in worktrees.`;
  }
  if (hasUnpushedChanges) {
    return t`Push your changes first: publishing from git discards changes that aren't pushed yet.`;
  }
  return t`Content from your synced git repo will appear in ${applicationName}'s navigation, and won't be editable.`;
}
