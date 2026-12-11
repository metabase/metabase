import type { ReactNode } from "react";
import { t } from "ttag";

import { Alert, Icon } from "metabase/ui";

type UnpushedChangesAlertProps = {
  children: ReactNode;
};

export function UnpushedChangesAlert({ children }: UnpushedChangesAlertProps) {
  return (
    <Alert
      color="warning"
      icon={<Icon name="warning" />}
      title={t`You have changes that aren't pushed yet`}
    >
      {children}
    </Alert>
  );
}
