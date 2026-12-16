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
import type { DataTestRun } from "metabase-types/api";

import type { DataTest, DataTestTab } from "../../types";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

type DataTestHeaderProps = {
  readonly test: Pick<DataTest, "name">;
  readonly testUrl: string;
  readonly runsUrl: string;
  readonly selectedTab: DataTestTab;
  readonly run?: Pick<DataTestRun, "start_time">;
  readonly actions?: ReactNode;
  readonly renderBreadcrumbs: (testBreadcrumbs: ReactNode) => ReactNode;
  readonly menu?: ReactNode;
  readonly "data-testid": string;
};

export function DataTestHeader({
  test,
  testUrl,
  runsUrl,
  selectedTab,
  run,
  actions,
  renderBreadcrumbs,
  menu,
  "data-testid": dataTestId,
}: DataTestHeaderProps) {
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
      menu={run === undefined ? menu : undefined}
      actions={actions}
      tabs={run === undefined ? <PillTabNavigation tabs={tabs} /> : undefined}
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
      data-testid={dataTestId}
    />
  );
}
