import { Link } from "metabase/common/components/Link";
import { ActionBreadcrumbs } from "metabase/data-studio/actions/components/ActionBreadcrumbs";
import * as Urls from "metabase/urls";
import type {
  ActionTest,
  DataTestRun,
  WritebackAction,
} from "metabase-types/api";

import type { DataTestTab } from "../../types";
import { DataTestHeader } from "../DataTestHeader";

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
  return (
    <DataTestHeader
      data-testid="action-test-header"
      test={test}
      testUrl={Urls.dataStudioActionTest(action.id, test.id)}
      runsUrl={Urls.dataStudioActionTestRuns(action.id, test.id)}
      selectedTab={selectedTab}
      run={run}
      renderBreadcrumbs={(testBreadcrumbs) => (
        <ActionBreadcrumbs action={action}>
          <Link to={Urls.dataStudioActionTestList(action.id)}>
            {action.name}
          </Link>
          {testBreadcrumbs}
        </ActionBreadcrumbs>
      )}
    />
  );
}
