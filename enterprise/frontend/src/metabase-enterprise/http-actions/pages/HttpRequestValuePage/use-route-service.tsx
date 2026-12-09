import type { SkipToken } from "@reduxjs/toolkit/query";
import type { ReactElement, ReactNode } from "react";
import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetHttpServiceQuery } from "metabase-enterprise/api";
import type { HttpRequestItemKey, HttpService } from "metabase-types/api";

/** The service of the route's `:serviceId` segment, as a query: its id, undefined for a segment that isn't one. */
function useRouteService() {
  const params = useParams<{ serviceId: string }>();
  const serviceId = Urls.extractEntityId(params.serviceId);
  const query = useGetHttpServiceQuery(serviceId ?? skipToken);
  return { serviceId, ...query };
}

type ValueQuery<Stored> = {
  currentData?: Stored;
  isFetching: boolean;
  error?: unknown;
};

type RouteValue<Stored> =
  | { service: HttpService; stored: Stored; tab: string | undefined }
  | { element: ReactElement };

/**
 * The service, the secret or variable that `useGetQuery` loads, and the optional `:tab` segment of the route's
 * `:serviceId/.../:id/:tab` segments; until both load, the element that shows their loading or error state.
 */
export function useRouteValue<Stored>(
  useGetQuery: (key: HttpRequestItemKey | SkipToken) => ValueQuery<Stored>,
  notFoundMessage: string,
): RouteValue<Stored> {
  const params = useParams<{ id: string; tab?: string }>();
  const id = Urls.extractEntityId(params.id);
  const service = useRouteService();
  const stored = useGetQuery(
    service.serviceId !== undefined && id !== undefined
      ? { serviceId: service.serviceId, id }
      : skipToken,
  );

  if (service.currentData === undefined || stored.currentData === undefined) {
    return {
      element: (
        <LoadingPage
          loading={service.isFetching || stored.isFetching}
          error={
            service.serviceId === undefined
              ? t`Service not found.`
              : id === undefined
                ? notFoundMessage
                : (service.error ?? stored.error)
          }
        />
      ),
    };
  }
  return {
    service: service.currentData,
    stored: stored.currentData,
    tab: params.tab,
  };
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
