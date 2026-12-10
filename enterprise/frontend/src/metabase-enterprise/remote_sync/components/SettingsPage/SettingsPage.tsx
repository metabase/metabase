import { t } from "ttag";

import { SettingsPageWrapper } from "metabase/settings-components";

import { SettingsForm } from "../SettingsForm";

export function SettingsPage() {
  return (
    <SettingsPageWrapper
      title={t`Git integration`}
      description={t`Keep your content in sync with a git repository.`}
    >
      <SettingsForm triggeredFrom="admin-settings" />
    </SettingsPageWrapper>
  );
}
