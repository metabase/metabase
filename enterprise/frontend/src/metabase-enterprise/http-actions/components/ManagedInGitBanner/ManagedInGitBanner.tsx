import type { ReactNode } from "react";
import { t } from "ttag";

import { Alert, Icon } from "metabase/ui";

type ManagedInGitBannerProps = {
  /** Where the page's content is changed. */
  children: ReactNode;
};

export function ManagedInGitBanner({ children }: ManagedInGitBannerProps) {
  return (
    <Alert
      variant="light"
      icon={<Icon name="info" />}
      title={t`Managed in git`}
      flex="none"
    >
      {children}
    </Alert>
  );
}
