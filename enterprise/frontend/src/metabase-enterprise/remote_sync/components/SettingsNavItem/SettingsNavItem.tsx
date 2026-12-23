import { t } from "ttag";

import { SettingsNavItem as AdminSettingsNavItem } from "metabase/admin/settings/components/SettingsNav";

export function SettingsNavItem() {
  return (
    <AdminSettingsNavItem
      path="git-sync"
      label={t`Git integration`}
      icon="git_branch"
    />
  );
}
