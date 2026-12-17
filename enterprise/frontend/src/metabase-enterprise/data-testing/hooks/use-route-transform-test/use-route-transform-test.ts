import { skipToken, useGetTransformQuery } from "metabase/api";
import { useParams } from "metabase/router";
import { useTransformPermissions } from "metabase/transforms/hooks/use-transform-permissions";
import * as Urls from "metabase/urls";

import { useRouteDataTest } from "../use-route-data-test";

type TransformTestRouteParams = {
  transformId: string;
};

export function useRouteTransformTest() {
  const params = useParams<TransformTestRouteParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const {
    data: transform,
    isLoading: isLoadingTransform,
    error: transformError,
  } = useGetTransformQuery(transformId ?? skipToken);
  const {
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTest("transform", transformId);
  const { readOnly, isLoadingDatabases, databasesError } =
    useTransformPermissions({ transform });

  return {
    transform,
    test,
    readOnly: readOnly ?? false,
    isLoading: isLoadingTransform || isLoadingTest || isLoadingDatabases,
    error: transformError ?? testError ?? databasesError,
  };
}
