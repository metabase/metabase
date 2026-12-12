import _ from "underscore";

import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { ImplicitActionDefinitionContent } from "metabase/data-studio/actions/components/ImplicitActionDefinitionContent";
import { QueryActionDefinitionContent } from "metabase/data-studio/actions/components/QueryActionDefinitionContent";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import { LazyHttpActionPage } from "metabase-enterprise/http-actions/routes";
import { isHttpAction } from "metabase-types/guards";

import { DataAppActionHeader } from "../../components/DataAppActionHeader";
import { useRouteDataAppAction } from "../../hooks/use-route-data-app-action";

/**
 * The definition of the app's action at `:actionId`; for an HTTP action, its page at the optional `:tab`, which a
 * query or implicit action doesn't have.
 */
export function DataAppActionDefinitionPage() {
  const { tab } = useParams<{ tab?: string }>();
  const { app, action, databases, isLoading, error } = useRouteDataAppAction();

  if (isLoading || error != null || app == null || action == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }
  if (isHttpAction(action)) {
    return (
      <LazyHttpActionPage key={action.id} app={app} action={action} tab={tab} />
    );
  }
  if (tab !== undefined) {
    return <NotFound />;
  }

  return (
    <PageContainer data-testid="data-app-action-definition">
      <DataAppActionHeader app={app} action={action} />
      {action.type === "implicit" ? (
        <ImplicitActionDefinitionContent
          tableId={action.table_id}
          kind={action.kind}
          readOnly
          onChangeTable={_.noop}
          onChangeKind={_.noop}
        />
      ) : (
        <QueryActionDefinitionContent action={action} databases={databases} />
      )}
    </PageContainer>
  );
}
