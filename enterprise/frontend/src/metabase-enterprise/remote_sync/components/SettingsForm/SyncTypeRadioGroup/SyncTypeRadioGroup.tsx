import { t } from "ttag";

import { FormRadioGroup } from "metabase/forms";
import { Radio, Stack } from "metabase/ui";

type SyncTypeRadioGroupProps = {
  label?: string;
  hasNonDefaultWorktrees: boolean;
};

export function SyncTypeRadioGroup({
  label,
  hasNonDefaultWorktrees,
}: SyncTypeRadioGroupProps) {
  return (
    <FormRadioGroup name="type" label={label}>
      <Stack gap="md">
        <Radio
          value="read-only"
          label={t`Publish from Git`}
          description={
            hasNonDefaultWorktrees
              ? t`Delete the worktrees first: only git-backed version control can work in worktrees.`
              : t`Content from your synced git repo will appear in Metabase's navigation, and won't be editable.`
          }
          disabled={hasNonDefaultWorktrees}
        />
        <Radio
          value="read-write"
          label={t`Use git-backed version control`}
          description={t`Metabase acts as a git client, allowing both pushing and pulling to the git repo.`}
        />
      </Stack>
    </FormRadioGroup>
  );
}
