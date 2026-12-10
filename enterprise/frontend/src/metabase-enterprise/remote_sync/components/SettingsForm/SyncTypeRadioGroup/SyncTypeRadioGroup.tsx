import { useField } from "formik";
import { t } from "ttag";

import { FormRadioGroup } from "metabase/forms";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Radio, Stack } from "metabase/ui";
import type { RemoteSyncType } from "metabase-types/api";

import { UnpushedChangesAlert } from "../UnpushedChangesAlert";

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
  const [{ value: type }] = useField<RemoteSyncType>("type");

  return (
    <FormRadioGroup name="type" label={label}>
      <Stack gap="md">
        <Radio
          value="read-only"
          label={t`Pull changes only`}
          description={getReadOnlyDescription(
            applicationName,
            hasNonDefaultWorktrees,
          )}
          disabled={hasNonDefaultWorktrees}
        />
        <Radio
          value="read-write"
          label={t`Pull and push changes`}
          description={t`Edit synced content in ${applicationName} and push your changes to the repository. Best for development.`}
        />
        {type === "read-only" && hasUnpushedChanges && (
          <UnpushedChangesAlert>
            {t`Choosing "Pull changes only" discards these changes when you save. Push them first to keep them.`}
          </UnpushedChangesAlert>
        )}
      </Stack>
    </FormRadioGroup>
  );
}

function getReadOnlyDescription(
  applicationName: string,
  hasNonDefaultWorktrees: boolean,
): string {
  if (hasNonDefaultWorktrees) {
    return t`Delete the worktrees first. Worktrees need to push changes.`;
  }
  return t`${applicationName} pulls content from the repository. Synced content can't be edited here. Best for production.`;
}
