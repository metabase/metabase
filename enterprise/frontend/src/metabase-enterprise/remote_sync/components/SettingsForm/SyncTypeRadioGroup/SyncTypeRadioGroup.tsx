import { t } from "ttag";

import { skipToken } from "metabase/api";
import { FormRadioGroup } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Radio, Stack } from "metabase/ui";
import { useListWorktreesQuery } from "metabase-enterprise/api";

type SyncTypeRadioGroupProps = {
  label?: string;
};

export function SyncTypeRadioGroup({ label }: SyncTypeRadioGroupProps) {
  const isEnabled = useSetting("remote-sync-enabled");
  const savedType = useSetting("remote-sync-type");
  const isWorktreesChecked = isEnabled === true && savedType === "read-write";
  const { data: worktrees } = useListWorktreesQuery(
    isWorktreesChecked ? undefined : skipToken,
  );
  const hasWorktrees = worktrees != null && worktrees.length > 0;

  return (
    <FormRadioGroup name="type" label={label}>
      <Stack gap="md">
        <Radio
          value="read-only"
          label={t`Publish from Git`}
          description={
            hasWorktrees
              ? t`Delete the worktrees first: only git-backed version control can work in worktrees.`
              : t`Content from your synced git repo will appear in Metabase's navigation, and won't be editable.`
          }
          disabled={hasWorktrees}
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
