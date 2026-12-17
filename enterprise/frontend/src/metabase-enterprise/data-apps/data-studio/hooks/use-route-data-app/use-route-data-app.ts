import { useParams } from "metabase/router";
import { useGetDataAppQuery } from "metabase-enterprise/api";

export function useRouteDataApp() {
  const { slug = "" } = useParams<{ slug: string }>();
  const query = useGetDataAppQuery(slug);
  return {
    app: query.currentData,
    isLoading:
      query.isFetching &&
      (query.currentData === undefined || query.error != null),
    error: query.isError ? query.error : undefined,
    refetch: query.refetch,
  };
}
