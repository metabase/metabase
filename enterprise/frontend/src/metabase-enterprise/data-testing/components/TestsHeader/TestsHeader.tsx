import type { ReactNode } from "react";
import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import * as Urls from "metabase/urls";

export type TestsTab = "suites" | "fixtures";

type TestsHeaderProps = {
  selectedTab: TestsTab;
  actions?: ReactNode;
};

export function TestsHeader({ selectedTab, actions }: TestsHeaderProps) {
  const tabs: PillTab[] = [
    {
      label: t`Suites`,
      to: Urls.dataStudioTestSuites(),
      icon: "test_tube",
      isSelected: selectedTab === "suites",
    },
    {
      label: t`Fixtures`,
      to: Urls.dataStudioTestFixtures(),
      icon: "table2",
      isSelected: selectedTab === "fixtures",
    },
  ];

  return (
    <PaneHeader
      data-testid="tests-header"
      breadcrumbs={<DataStudioBreadcrumbs>{t`Tests`}</DataStudioBreadcrumbs>}
      tabs={<PillTabNavigation tabs={tabs} />}
      actions={actions}
      py={0}
      mb="lg"
    />
  );
}
