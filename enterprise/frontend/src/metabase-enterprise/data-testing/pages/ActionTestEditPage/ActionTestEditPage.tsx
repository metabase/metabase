import { Link } from "metabase/common/components/Link";
import { ActionBreadcrumbs } from "metabase/data-studio/actions/components/ActionBreadcrumbs";
import { useRouteAction } from "metabase/data-studio/actions/hooks/use-route-action";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { DataTestEditPage } from "../../components/DataTestEditPage";
import { useRouteDataTestEdit } from "../../hooks/use-route-data-test-edit";
import { ActionTestParametersEditor } from "../../test-types/action/ActionTestParametersEditor";

type ActionTestEditPageParams = {
  actionId: string;
};

export function ActionTestEditPage() {
  const params = useParams<ActionTestEditPageParams>();
  const actionId = Urls.extractEntityId(params.actionId);
  const {
    action,
    isLoading: isLoadingAction,
    error: actionError,
  } = useRouteAction();
  const {
    isNew,
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTestEdit("action", actionId);

  return (
    <DataTestEditPage
      testType="action"
      subject={action}
      subjectId={actionId}
      isNew={isNew}
      test={test}
      isLoading={isLoadingAction || isLoadingTest}
      error={actionError ?? testError}
      renderBreadcrumbs={(action, testBreadcrumbs) => (
        <ActionBreadcrumbs action={action}>
          <Link to={Urls.dataStudioActionTestList(action.id)}>
            {action.name}
          </Link>
          {testBreadcrumbs}
        </ActionBreadcrumbs>
      )}
      renderParameters={(action, { parameters, onChange }) => (
        <ActionTestParametersEditor
          action={action}
          parameters={parameters}
          onChange={onChange}
        />
      )}
    />
  );
}
