import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";

import { DataAppActionList } from "../../components/DataAppActionList";
import { DataAppHeader } from "../../components/DataAppHeader";
import { useRouteDataApp } from "../../hooks/use-route-data-app";

export function DataAppActionsPage() {
  const { app, isLoading, error } = useRouteDataApp();

  if (isLoading || error != null || app == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="data-app-actions" gap="lg">
      <DataAppHeader app={app} />
      <DataAppActionList app={app} />
    </PageContainer>
  );
}
