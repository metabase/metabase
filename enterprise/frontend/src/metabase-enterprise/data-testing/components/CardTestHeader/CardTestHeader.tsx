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
import type { Card, CardTest } from "metabase-types/api";

import type { DataTestTab } from "../../types";

type CardTestHeaderProps = {
  readonly card: Card;
  readonly test: CardTest;
  readonly selectedTab: DataTestTab;
};

export function CardTestHeader({
  card,
  test,
  selectedTab,
}: CardTestHeaderProps) {
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: Urls.dataStudioMetricTest(card.id, test.id),
      isSelected: selectedTab === "overview",
    },
    {
      label: t`Runs`,
      to: Urls.dataStudioMetricTestRuns(card.id, test.id),
      isSelected: selectedTab === "runs",
    },
  ];

  return (
    <PaneHeader
      title={<PanelHeaderTitle>{test.name}</PanelHeaderTitle>}
      icon="test_tube"
      tabs={<PillTabNavigation tabs={tabs} />}
      breadcrumbs={
        <DataStudioMetricBreadcrumbs card={card}>
          <Link to={Urls.dataStudioMetricTestList(card.id)}>{card.name}</Link>
          {test.name}
        </DataStudioMetricBreadcrumbs>
      }
      data-testid="card-test-header"
    />
  );
}
