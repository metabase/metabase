import { t } from "ttag";

import { FormRadioGroup } from "metabase/forms";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Radio, Stack } from "metabase/ui";

type SyncTypeRadioGroupProps = {
  label?: string;
  hasNonDefaultWorktrees: boolean;
};

export function SyncTypeRadioGroup({
  label,
  hasNonDefaultWorktrees,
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
          )}
          disabled={hasNonDefaultWorktrees}
        />
        <Radio
          value="read-write"
          label={t`Use git-backed version control`}
          description={t`${applicationName} acts as a git client: it can push changes to the git repo and pull changes from the repo.`}
        />
      </Stack>
    </FormRadioGroup>
  );
}

function getReadOnlyDescription(
  applicationName: string,
  hasNonDefaultWorktrees: boolean,
): string {
  if (hasNonDefaultWorktrees) {
    return t`Delete the worktrees first: only git-backed version control can work in worktrees.`;
  }
  return t`Content from your synced git repo will appear in ${applicationName}'s navigation, and won't be editable. Setting this up replaces what's in your Library with the repo's content.`;
}
