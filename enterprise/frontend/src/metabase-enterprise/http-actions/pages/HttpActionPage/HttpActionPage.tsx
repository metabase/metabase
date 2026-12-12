import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Center } from "metabase/ui";
import { useListHttpServicesQuery } from "metabase-enterprise/api";
import type { DataApp, HttpAction } from "metabase-types/api";

import { HttpRequestActionPage } from "./HttpRequestActionPage";

type HttpActionPageProps = {
  app: DataApp;
  action: HttpAction;
  /** The URL's `:tab` segment. */
  tab: string | undefined;
};

/** The page of the app's HTTP action, with the service it calls, or none when that one is missing. */
export function HttpActionPage({ app, action, tab }: HttpActionPageProps) {
  const { data: services, isLoading, error } = useListHttpServicesQuery();

  if (isLoading || error !== undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <HttpRequestActionPage
      app={app}
      action={action}
      service={services?.find(
        (service) => service.entity_id === action.http_action.service,
      )}
      tabSegment={tab}
    />
  );
}
