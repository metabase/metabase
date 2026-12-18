import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";

import { DataAppHeader } from "../../components/DataAppHeader";
import { DataAppQuestionList } from "../../components/DataAppQuestionList";
import { useRouteDataApp } from "../../hooks/use-route-data-app";

export function DataAppQuestionsPage() {
  const { app, isLoading, error } = useRouteDataApp();

  if (isLoading || error != null || app == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="data-app-questions" gap="lg">
      <DataAppHeader app={app} />
      <DataAppQuestionList app={app} />
    </PageContainer>
  );
}
