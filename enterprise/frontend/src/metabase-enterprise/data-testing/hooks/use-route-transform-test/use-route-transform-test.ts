import { t } from "ttag";

import { skipToken, useGetTransformQuery } from "metabase/api";
import { useParams } from "metabase/router";
import { useTransformPermissions } from "metabase/transforms/hooks/use-transform-permissions";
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
    currentData: transform,
    isFetching: isFetchingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId ?? skipToken);
  const isLoadingTransform = isFetchingTransform && transform === undefined;
  const {
    currentData: test,
    isFetching: isFetchingTest,
    error: testError,
  } = useGetTransformTestQuery(testId ?? skipToken);
  const isLoadingTest = isFetchingTest && test === undefined;
  const { readOnly, isLoadingDatabases, databasesError } =
    useTransformPermissions({ transform });

  const isLoading = isLoadingTransform || isLoadingTest || isLoadingDatabases;
  const isMissing =
    transformId === undefined ||
    testId === undefined ||
    (test !== undefined && test.transform_id !== transformId);
  const notFoundError = !isLoading && isMissing ? t`Not found.` : undefined;

  return {
    transform,
    test: isMissing ? undefined : test,
    readOnly: readOnly ?? false,
    isLoading,
    error: transformError ?? testError ?? databasesError ?? notFoundError,
  };
}
