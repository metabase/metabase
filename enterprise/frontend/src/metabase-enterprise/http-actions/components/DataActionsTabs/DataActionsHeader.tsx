import type { ReactNode } from "react";
import { t } from "ttag";

import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";

import { DataActionsTabs } from "./DataActionsTabs";

type DataActionsHeaderProps = {
  /** At the right, such as the Cancel and Save of the page's form. */
  actions?: ReactNode;
};

/** The header of the Data actions page's Services and Identity tabs. */
export function DataActionsHeader({ actions }: DataActionsHeaderProps) {
  return (
    <PaneHeader
      breadcrumbs={
        <DataStudioBreadcrumbs>{t`Data actions`}</DataStudioBreadcrumbs>
      }
      tabs={<DataActionsTabs />}
      actions={actions}
      mb="lg"
      data-testid="data-actions-header"
    />
  );
}
