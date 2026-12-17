import type { ReactNode } from "react";
import { t } from "ttag";

import { AppSwitcher } from "metabase/nav/components/AppSwitcher";
import { TestDetailHeader } from "metabase/ui";
import type { DataTestRun } from "metabase-types/api";

import { useTestLink } from "../../hooks/use-test-link";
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
  readonly renderBreadcrumbs: (testBreadcrumbs: ReactNode) => ReactNode;
  readonly "data-testid": string;
};

export function DataTestHeader({
  test,
  testUrl,
  runsUrl,
  selectedTab,
  run,
  renderBreadcrumbs,
  "data-testid": dataTestId,
}: DataTestHeaderProps) {
  const getLink = useTestLink();
  return (
    <TestDetailHeader
      title={
        run !== undefined ? (
          <DataTestRunTitle startTime={run.start_time} />
        ) : (
          test.name
        )
      }
      icon="test_tube"
      actions={<AppSwitcher />}
      navigation={
        run === undefined
          ? {
              active: selectedTab,
              overview: { label: t`Overview`, ...getLink(testUrl) },
              runs: { label: t`Runs`, ...getLink(runsUrl) },
            }
          : undefined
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
      data-testid={dataTestId}
    />
  );
}
