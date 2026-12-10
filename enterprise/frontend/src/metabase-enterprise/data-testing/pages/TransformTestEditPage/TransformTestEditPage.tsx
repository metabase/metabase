import { skipToken, useGetTransformQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { DataTestEditPage } from "../../components/DataTestEditPage";
import { TransformTestBreadcrumbs } from "../../components/TransformTestHeader";
import { useRouteDataTestEdit } from "../../hooks/use-route-data-test-edit";

type TransformTestEditPageParams = {
  transformId: string;
};

export function TransformTestEditPage() {
  const params = useParams<TransformTestEditPageParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const {
    currentData: transform,
    isFetching: isFetchingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId ?? skipToken);
  const {
    isNew,
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTestEdit("transform", transformId);

  return (
    <DataTestEditPage
      testType="transform"
      subject={transform}
      subjectId={transformId}
      isNew={isNew}
      test={test}
      isLoading={(isFetchingTransform && !transform) || isLoadingTest}
      error={transformError ?? testError}
      renderBreadcrumbs={(transform, testBreadcrumbs) => (
        <TransformTestBreadcrumbs transform={transform}>
          {testBreadcrumbs}
        </TransformTestBreadcrumbs>
      )}
    />
  );
}
