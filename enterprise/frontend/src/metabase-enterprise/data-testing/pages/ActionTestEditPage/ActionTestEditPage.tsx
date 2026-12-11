import { Link } from "metabase/common/components/Link";
import { ActionBreadcrumbs } from "metabase/data-studio/actions/components/ActionBreadcrumbs";
import { useRouteAction } from "metabase/data-studio/actions/hooks/use-route-action";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { DataTestEditPage } from "../../components/DataTestEditPage";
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

  return (
    <DataTestEditPage
      testType="action"
      subject={action}
      subjectId={actionId}
      isLoading={isLoadingAction}
      error={actionError}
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
