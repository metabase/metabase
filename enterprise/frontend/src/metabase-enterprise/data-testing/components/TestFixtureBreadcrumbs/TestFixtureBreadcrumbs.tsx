import type { ReactNode } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import * as Urls from "metabase/urls";

type TestFixtureBreadcrumbsProps = {
  children: ReactNode;
};

export function TestFixtureBreadcrumbs({
  children,
}: TestFixtureBreadcrumbsProps) {
  return (
    <DataStudioBreadcrumbs>
      <Link to={Urls.dataStudioTestFixtures()}>{t`Test fixtures`}</Link>
      {children}
    </DataStudioBreadcrumbs>
  );
}
