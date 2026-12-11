import { skipToken, useGetTransformQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { useParams } from "metabase/router";
import { TransformHeader } from "metabase/transforms/components/TransformHeader";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { DataTestList } from "../../components/DataTestList";

type TransformTestListPageParams = {
  transformId: string;
};

export function TransformTestListPage() {
  const params = useParams<TransformTestListPageParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const {
    data: transform,
    isLoading,
    error,
  } = useGetTransformQuery(transformId ?? skipToken);

  if (transform == null || isLoading || error != null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="transform-test-list">
      <TransformHeader transform={transform} readOnly={!transform.can_write} />
      <DataTestList testType="transform" subjectId={transform.id} />
    </PageContainer>
  );
}
