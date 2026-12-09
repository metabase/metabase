import { skipToken } from "metabase/api";
import { useParams } from "metabase/router";
import { useGetTestSuiteQuery } from "metabase-enterprise/api";

export function useRouteTestSuite() {
  const { suiteId } = useParams<{ suiteId: string }>();
  const id = Number(suiteId);
  const { data, isLoading, error } = useGetTestSuiteQuery(
    Number.isInteger(id) && id > 0 ? id : skipToken,
  );
  return { suite: data, isLoading, error };
}
