import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DependencyGraphTab } from "metabase/common/data-studio/components/DependencyGraphTab";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { ActionHeader } from "../../components/ActionHeader";
import { useRouteAction } from "../../hooks/use-route-action";

export function ActionDependenciesPage() {
  const { action, isLoading, error } = useRouteAction();

  if (isLoading || error != null || action == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="action-dependencies">
      <ActionHeader action={action} />
      <DependencyGraphTab
        baseUrl={Urls.dataStudioActionDependencies(action.id)}
        entry={{ id: action.id, type: "action" }}
      />
    </PageContainer>
  );
}
