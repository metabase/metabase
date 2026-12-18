import type { ReactNode } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetHttpServiceQuery } from "metabase-enterprise/api";
import type { HttpService } from "metabase-types/api";

/** The service of the route's `:serviceId` segment, as a query: its id, undefined for a segment that isn't one. */
function useRouteService() {
  const params = useParams<{ serviceId: string }>();
  const serviceId = Urls.extractEntityId(params.serviceId);
  const query = useGetHttpServiceQuery(serviceId ?? skipToken);
  return { serviceId, ...query };
}

type RouteServiceGateProps = {
  children: (service: HttpService) => ReactNode;
};

/** Renders `children` with the service of the route's `:serviceId` segment once it loads. */
export function RouteServiceGate({ children }: RouteServiceGateProps) {
  const {
    serviceId,
    currentData: service,
    isFetching,
    error,
  } = useRouteService();

  if (service === undefined) {
    return (
      <LoadingPage
        loading={isFetching}
        error={serviceId === undefined ? t`Service not found.` : error}
      />
    );
  }
  return <>{children(service)}</>;
}

function LoadingPage({ loading, error }: { loading: boolean; error: unknown }) {
  return (
    <Center h="100%">
      <LoadingAndErrorWrapper loading={loading} error={error} />
    </Center>
  );
}
