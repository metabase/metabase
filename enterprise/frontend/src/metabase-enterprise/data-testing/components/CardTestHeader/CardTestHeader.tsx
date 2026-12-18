import { Link } from "metabase/common/components/Link";
import * as Urls from "metabase/urls";
import { DataStudioMetricBreadcrumbs } from "metabase-enterprise/data-studio/library/metrics/components/DataStudioMetricBreadcrumbs";
import type { Card, CardTest, DataTestRun } from "metabase-types/api";

import type { DataTestTab } from "../../types";
import { DataTestHeader } from "../DataTestHeader";

type CardTestHeaderProps = {
  readonly card: Card;
  readonly test: CardTest;
  readonly selectedTab: DataTestTab;
  readonly run?: DataTestRun;
};

export function CardTestHeader({
  card,
  test,
  selectedTab,
  run,
}: CardTestHeaderProps) {
  return (
    <DataTestHeader
      data-testid="card-test-header"
      test={test}
      testUrl={Urls.dataStudioMetricTest(card.id, test.id)}
      runsUrl={Urls.dataStudioMetricTestRuns(card.id, test.id)}
      selectedTab={selectedTab}
      run={run}
      renderBreadcrumbs={(testBreadcrumbs) => (
        <DataStudioMetricBreadcrumbs card={card}>
          <Link to={Urls.dataStudioMetricTestList(card.id)}>{card.name}</Link>
          {testBreadcrumbs}
        </DataStudioMetricBreadcrumbs>
      )}
    />
  );
}
