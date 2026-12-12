import type { ReactNode } from "react";
import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import type { DataTestRun, DataTestType } from "metabase-types/api";

import type { DataTestByType, DataTestTab } from "../../types";
import { DataTestActionsMenu } from "../DataTestActionsMenu";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

type DataTestHeaderProps<K extends DataTestType> = {
  readonly testType: K;
  readonly test: DataTestByType[K];
  readonly testUrl: string;
  readonly runsUrl: string;
  readonly selectedTab: DataTestTab;
  readonly run?: DataTestRun;
  readonly renderBreadcrumbs: (testBreadcrumbs: ReactNode) => ReactNode;
};

export function DataTestHeader<K extends DataTestType>({
  testType,
  test,
  testUrl,
  runsUrl,
  selectedTab,
  run,
  renderBreadcrumbs,
}: DataTestHeaderProps<K>) {
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: testUrl,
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
          {run !== undefined ? (
            <DataTestRunTitle startTime={run.start_time} />
          ) : (
            test.name
          )}
        </PanelHeaderTitle>
      }
      icon="test_tube"
      tabs={run === undefined ? <PillTabNavigation tabs={tabs} /> : undefined}
      actions={
        run === undefined ? (
          <DataTestActionsMenu testType={testType} test={test} />
        ) : undefined
      }
      breadcrumbs={renderBreadcrumbs(
        run !== undefined
          ? getDataTestRunBreadcrumbs({
              testName: test.name,
              testUrl,
              runsUrl,
              run,
            })
          : test.name,
      )}
      data-testid={`${testType}-test-header`}
    />
  );
}
