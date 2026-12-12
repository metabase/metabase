import { skipToken } from "metabase/api";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { useGetHttpServiceQuery } from "metabase-enterprise/api";

/** The service of the route's `:serviceId` segment, as a query: its id, undefined for a segment that isn't one. */
export function useRouteService() {
  const params = useParams<{ serviceId: string }>();
  const serviceId = Urls.extractEntityId(params.serviceId);
  const query = useGetHttpServiceQuery(serviceId ?? skipToken);
  return { serviceId, ...query };
}
