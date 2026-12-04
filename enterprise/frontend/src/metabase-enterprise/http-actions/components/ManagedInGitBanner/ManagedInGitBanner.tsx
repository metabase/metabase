import { t } from "ttag";

import { Alert, Icon } from "metabase/ui";

export function ManagedInGitBanner() {
  return (
    <Alert
      variant="light"
      icon={<Icon name="info" />}
      title={t`Managed in git`}
    >
      {t`Remote sync is read-only, so HTTP actions can only be changed in the repository.`}
    </Alert>
  );
}
