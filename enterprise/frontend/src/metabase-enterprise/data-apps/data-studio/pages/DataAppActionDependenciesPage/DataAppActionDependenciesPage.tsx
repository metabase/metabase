import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DependencyGraphTab } from "metabase/common/data-studio/components/DependencyGraphTab";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { DataAppActionHeader } from "../../components/DataAppActionHeader";
import { useRouteDataAppAction } from "../../hooks/use-route-data-app-action";

export function DataAppActionDependenciesPage() {
  const { app, action, isLoading, error } = useRouteDataAppAction();

  if (isLoading || error != null || app == null || action == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="data-app-action-dependencies">
      <DataAppActionHeader app={app} action={action} />
      <DependencyGraphTab
        baseUrl={Urls.dataStudioDataAppActionDependencies(app.slug, action.id)}
        entry={{ id: action.id, type: "action" }}
      />
    </PageContainer>
  );
}
