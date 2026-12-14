import { useEffect, useState } from "react";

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
  const { test, isLoading, isFetching, error } = useRouteDataTest(
    testType,
    isNew ? undefined : subjectId,
  );
  const [hasFetchedFreshTest, setHasFetchedFreshTest] = useState(!isFetching);

  useEffect(() => {
    if (!isFetching) {
      setHasFetchedFreshTest(true);
    }
  }, [isFetching]);

  return {
    isNew,
    test: isNew ? undefined : test,
    isLoading: isNew ? false : isLoading || !hasFetchedFreshTest,
    error: isNew ? undefined : error,
  };
}
