import { t } from "ttag";

import { skipToken } from "metabase/api";
import { useLocation, useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import type { DataTestType } from "metabase-types/api";

import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestSubjectId } from "../../types";

type DataTestRouteParams = {
  testId: string;
  runId?: string;
};

export function useRouteDataTest<K extends DataTestType>(
  testType: K,
  subjectId: DataTestSubjectId | undefined,
) {
  const params = useParams<DataTestRouteParams>();
  const { search } = useLocation();
  const isAppRun = !!params.runId && new URLSearchParams(search).has("dataApp");
  const testId = Urls.extractEntityId(params.testId);
  const definition = getDataTestTypeDefinition(testType);
  const canRequestTest = subjectId !== undefined && testId !== undefined;
  const {
    currentData: test,
    isFetching,
    error,
  } = definition.useGetTestQuery(canRequestTest ? testId : skipToken, {
    refetchOnMountOrArgChange: isAppRun,
  });
  const isLoading = isFetching && (isAppRun || test === undefined);

  const isMissing =
    !canRequestTest ||
    (test !== undefined && definition.getSubjectId(test) !== subjectId);
  const notFoundError = !isLoading && isMissing ? t`Not found.` : undefined;

  return {
    test: isMissing ? undefined : test,
    isLoading,
    error: error ?? notFoundError,
  };
}
