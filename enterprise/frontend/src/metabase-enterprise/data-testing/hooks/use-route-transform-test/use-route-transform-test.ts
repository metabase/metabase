import { t } from "ttag";

import { skipToken, useGetTransformQuery } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { useGetTransformTestQuery } from "metabase-enterprise/api";

type TransformTestRouteParams = {
  transformId: string;
  testId: string;
};

export function useRouteTransformTest() {
  const params = useParams<TransformTestRouteParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const testId = Urls.extractEntityId(params.testId);
  const {
    data: transform,
    isLoading: isLoadingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId ?? skipToken);
  const {
    currentData: test,
    isFetching: isFetchingTest,
    error: testError,
  } = useGetTransformTestQuery(testId ?? skipToken);
  const isLoadingTest = isFetchingTest && test === undefined;

  const isLoading = isLoadingTransform || isLoadingTest;
  const isMissing =
    transformId === undefined ||
    testId === undefined ||
    (test !== undefined && test.transform_id !== transformId);
  const notFoundError = !isLoading && isMissing ? t`Not found.` : undefined;

  return {
    transform,
    test: isMissing ? undefined : test,
    readOnly: !transform?.can_write,
    isLoading,
    error: transformError ?? testError ?? notFoundError,
  };
}
