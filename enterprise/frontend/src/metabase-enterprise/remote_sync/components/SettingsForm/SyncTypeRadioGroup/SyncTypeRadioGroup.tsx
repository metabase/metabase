import { t } from "ttag";

import { skipToken } from "metabase/api";
import { FormRadioGroup } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Radio, Stack } from "metabase/ui";
import { useGetRemoteSyncIsDirtyQuery } from "metabase-enterprise/api";

type SyncTypeRadioGroupProps = {
  label?: string;
};

export function SyncTypeRadioGroup({ label }: SyncTypeRadioGroupProps) {
  const isEnabled = useSetting("remote-sync-enabled");
  const savedType = useSetting("remote-sync-type");
  const isDirtyChecked = isEnabled === true && savedType === "read-write";
  const { data: dirtyState } = useGetRemoteSyncIsDirtyQuery(
    isDirtyChecked ? undefined : skipToken,
  );
  const hasUnpushedChanges = dirtyState?.is_dirty === true;
  const isReadOnlyBlocked = isDirtyChecked && dirtyState?.is_dirty !== false;

  return (
    <FormRadioGroup name="type" label={label}>
      <Stack gap="md">
        <Radio
          value="read-only"
          label={t`Publish from Git`}
          description={
            hasUnpushedChanges
              ? t`Push your changes first: publishing from git discards changes that aren't pushed yet.`
              : t`Content from your synced git repo will appear in Metabase's navigation, and won't be editable.`
          }
          disabled={isReadOnlyBlocked}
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
