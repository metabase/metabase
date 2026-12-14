import { useFormikContext } from "formik";
import { jt, t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useDocsUrl } from "metabase/common/hooks";
import { FormRadioGroup } from "metabase/forms";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { useSetting } from "metabase/settings";
import { Alert, Icon, Radio, Stack } from "metabase/ui";

import type { SettingsFormValues } from "../../../types";

import { getHasOverwriteWarning } from "./utils";

type SyncTypeRadioGroupProps = {
  label?: string;
  hasSyncedContent: boolean;
  hasNonDefaultWorktrees: boolean;
};

export function SyncTypeRadioGroup({
  label,
  hasSyncedContent,
  hasNonDefaultWorktrees,
}: SyncTypeRadioGroupProps) {
  const applicationName = useSelector(getApplicationName);
  const { values } = useFormikContext<SettingsFormValues>();
  const savedType = useSetting("git-sync-type");
  const isEnabled = useSetting("git-sync-enabled");
  const hasOverwriteWarning = getHasOverwriteWarning({
    type: values.type,
    savedType,
    isEnabled,
    hasSyncedContent,
  });
  const { url: docsUrl, showMetabaseLinks } = useDocsUrl(
    "data-modeling/semantic-layer/git-integration",
  );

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
        {hasOverwriteWarning && (
          <Alert
            color="warning"
            icon={<Icon name="warning" />}
            title={t`Existing content may be overwritten`}
          >
            {jt`Saving these settings will pull content from the repository. Existing content managed by Git sync may be replaced or deleted. ${
              showMetabaseLinks && (
                <ExternalLink key="docs" href={docsUrl}>
                  {t`Learn more`}
                </ExternalLink>
              )
            }`}
          </Alert>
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
    return t`Delete the worktrees first: only git-backed version control can work in worktrees.`;
  }
  return t`Content from your synced git repo will appear in ${applicationName}'s navigation, and won't be editable.`;
}
