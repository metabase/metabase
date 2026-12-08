import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { DataModelBreadcrumbs } from "metabase/data-studio/common/components/DataModelBreadcrumbs";
import { PublishedTableBreadcrumbs } from "metabase/data-studio/common/components/PublishedTableBreadcrumbs";
import type {
  DataTestRun,
  Segment,
  SegmentTest,
  Table,
} from "metabase-types/api";

import type { SegmentTestUrls } from "../../hooks/use-segment-test-urls";
import type { DataTestTab } from "../../types";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

type SegmentTestHeaderProps = {
  segment: Segment;
  table: Table;
  test: SegmentTest;
  urls: SegmentTestUrls;
  selectedTab: DataTestTab;
  run?: DataTestRun;
};

export function SegmentTestHeader({
  segment,
  table,
  test,
  urls,
  selectedTab,
  run,
}: SegmentTestHeaderProps) {
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: urls.getTestUrl(segment.id, test.id),
      isSelected: selectedTab === "overview",
    },
    {
      label: t`Runs`,
      to: urls.getTestRunsUrl(segment.id, test.id),
      isSelected: selectedTab === "runs",
    },
  ];
  const Breadcrumbs =
    urls.location === "data-model"
      ? DataModelBreadcrumbs
      : PublishedTableBreadcrumbs;

  return (
    <PaneHeader
      title={
        <PanelHeaderTitle>
          {run !== undefined ? (
            <DataTestRunTitle startTime={run.start_time} />
          ) : (
            test.name
          )}
        </PanelHeaderTitle>
      }
      icon="test_tube"
      tabs={run === undefined ? <PillTabNavigation tabs={tabs} /> : undefined}
      breadcrumbs={
        <Breadcrumbs
          table={table}
          entityName={segment.name}
          newEntityLabel={t`New segment`}
          tableListUrl={urls.segmentListUrl}
          entityUrl={urls.getTestListUrl(segment.id)}
        >
          {run !== undefined
            ? getDataTestRunBreadcrumbs({
                testName: test.name,
                testUrl: urls.getTestUrl(segment.id, test.id),
                runsUrl: urls.getTestRunsUrl(segment.id, test.id),
                run,
              })
            : test.name}
        </Breadcrumbs>
      }
      data-testid="segment-test-header"
    />
  );
}
