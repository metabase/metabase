import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { ActionHeader } from "metabase/data-studio/actions/components/ActionHeader";
import { useRouteAction } from "metabase/data-studio/actions/hooks/use-route-action";
import { Center } from "metabase/ui";

import { DataTestList } from "../../components/DataTestList";

export function ActionTestListPage() {
  const { action, isLoading, error } = useRouteAction();

  const isReady = action !== undefined && !isLoading && error === undefined;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="action-test-list">
      <ActionHeader action={action} />
      {action.type === "query" ? (
        <DataTestList testType="action" subjectId={action.id} />
      ) : (
        <Center h="100%">
          <ListEmptyState label={t`Only query actions can be tested`} />
        </Center>
      )}
    </PageContainer>
  );
}
