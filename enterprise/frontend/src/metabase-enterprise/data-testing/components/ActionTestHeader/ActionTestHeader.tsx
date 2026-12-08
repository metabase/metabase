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
import { ActionBreadcrumbs } from "metabase/data-studio/actions/components/ActionBreadcrumbs";
import * as Urls from "metabase/urls";
import type {
  ActionTest,
  DataTestRun,
  WritebackAction,
} from "metabase-types/api";

import type { DataTestTab } from "../../types";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../DataTestRunTitle";

type ActionTestHeaderProps = {
  readonly action: WritebackAction;
  readonly test: ActionTest;
  readonly selectedTab: DataTestTab;
  readonly run?: DataTestRun;
};

export function ActionTestHeader({
  action,
  test,
  selectedTab,
  run,
}: ActionTestHeaderProps) {
  const overviewUrl = Urls.dataStudioActionTest(action.id, test.id);
  const runsUrl = Urls.dataStudioActionTestRuns(action.id, test.id);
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
        <ActionBreadcrumbs action={action}>
          <Link to={Urls.dataStudioActionTestList(action.id)}>
            {action.name}
          </Link>
          {run !== undefined
            ? getDataTestRunBreadcrumbs({
                testName: test.name,
                testUrl: overviewUrl,
                runsUrl,
                run,
              })
            : test.name}
        </ActionBreadcrumbs>
      }
      data-testid="action-test-header"
    />
  );
}
