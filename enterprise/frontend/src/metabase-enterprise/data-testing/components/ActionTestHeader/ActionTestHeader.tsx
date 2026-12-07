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
import type { ActionTest, WritebackAction } from "metabase-types/api";

import type { DataTestTab } from "../../types";

type ActionTestHeaderProps = {
  action: WritebackAction;
  test: ActionTest;
  selectedTab: DataTestTab;
};

export function ActionTestHeader({
  action,
  test,
  selectedTab,
}: ActionTestHeaderProps) {
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: Urls.dataStudioActionTest(action.id, test.id),
      isSelected: selectedTab === "overview",
    },
    {
      label: t`Runs`,
      to: Urls.dataStudioActionTestRuns(action.id, test.id),
      isSelected: selectedTab === "runs",
    },
  ];

  return (
    <PaneHeader
      title={<PanelHeaderTitle>{test.name}</PanelHeaderTitle>}
      icon="test_tube"
      tabs={<PillTabNavigation tabs={tabs} />}
      breadcrumbs={
        <ActionBreadcrumbs action={action}>
          <Link to={Urls.dataStudioActionTestList(action.id)}>
            {action.name}
          </Link>
          {test.name}
        </ActionBreadcrumbs>
      }
      data-testid="action-test-header"
    />
  );
}
