import { useParams } from "metabase/router";
import type { DataTestType } from "metabase-types/api";

import type { DataTestSubjectId } from "../../types";
import { useRouteDataTest } from "../use-route-data-test";

type DataTestEditRouteParams = {
  testId?: string;
};

export function useRouteDataTestEdit<K extends DataTestType>(
  testType: K,
  subjectId: DataTestSubjectId | undefined,
) {
  const { testId } = useParams<DataTestEditRouteParams>();
  const isNew = testId === undefined;
  const { test, isLoading, error } = useRouteDataTest(
    testType,
    isNew ? undefined : subjectId,
  );

  return {
    isNew,
    test: isNew ? undefined : test,
    isLoading: isNew ? false : isLoading,
    error: isNew ? undefined : error,
  };
}
