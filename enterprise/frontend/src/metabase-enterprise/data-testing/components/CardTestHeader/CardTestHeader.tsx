import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import * as Urls from "metabase/urls";
import { DataStudioMetricBreadcrumbs } from "metabase-enterprise/data-studio/library/metrics/components/DataStudioMetricBreadcrumbs";
import type { Card, CardTest, DataTestRun } from "metabase-types/api";

import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

import type { DataTestTab } from "../../types";

type CardTestHeaderProps = {
  card: Card;
  test: CardTest;
  selectedTab: DataTestTab;
  run?: DataTestRun;
};

export function CardTestHeader({
  card,
  test,
  selectedTab,
  run,
}: CardTestHeaderProps) {
  const overviewUrl = Urls.dataStudioMetricTest(card.id, test.id);
  const runsUrl = Urls.dataStudioMetricTestRuns(card.id, test.id);
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: overviewUrl,
      isSelected: selectedTab === "overview",
    },
    {
      label: t`Runs`,
      to: runsUrl,
      isSelected: selectedTab === "runs",
    },
  ];

  return (
    <PaneHeader
      title={
        <PanelHeaderTitle>
          {run != null ? <DataTestRunTitle run={run} /> : test.name}
        </PanelHeaderTitle>
      }
      icon="test_tube"
      tabs={run == null ? <PillTabNavigation tabs={tabs} /> : undefined}
      breadcrumbs={
        <DataStudioMetricBreadcrumbs card={card}>
          <Link to={Urls.dataStudioMetricTestList(card.id)}>{card.name}</Link>
          {run != null
            ? getDataTestRunBreadcrumbs({
                testName: test.name,
                testUrl: overviewUrl,
                runsUrl,
                run,
              })
            : test.name}
        </DataStudioMetricBreadcrumbs>
      }
      data-testid="card-test-header"
    />
  );
}
