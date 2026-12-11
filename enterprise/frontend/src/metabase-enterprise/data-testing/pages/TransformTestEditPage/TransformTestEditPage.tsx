import { skipToken, useGetTransformQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";

import { DataTestEditPage } from "../../components/DataTestEditPage";
import { TransformTestBreadcrumbs } from "../../components/TransformTestHeader";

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

  return (
    <DataTestEditPage
      testType="transform"
      subject={transform}
      subjectId={transformId}
      isLoading={isFetchingTransform && !transform}
      error={transformError}
      renderBreadcrumbs={(transform, testBreadcrumbs) => (
        <TransformTestBreadcrumbs transform={transform}>
          {testBreadcrumbs}
        </TransformTestBreadcrumbs>
      )}
    />
  );
}
