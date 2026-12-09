import { t } from "ttag";

import { useSearchParams } from "metabase/router";
import {
  useDeleteHttpRequestSecretMutation,
  useGetHttpRequestSecretQuery,
} from "metabase-enterprise/api";
import type { HttpService, StoredHttpRequestSecret } from "metabase-types/api";

import {
  HttpRequestSecretFields,
  useHttpRequestSecretForm,
} from "../../components/HttpRequestSecretForm";

import { HttpRequestValuePage } from "./HttpRequestValuePage";
import { RouteServiceGate, useRouteValue } from "./use-route-service";

/** The page of the secret at `:serviceId/secrets/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestSecretPage() {
  const route = useRouteValue(
    useGetHttpRequestSecretQuery,
    t`Secret not found.`,
  );

  if ("element" in route) {
    return route.element;
  }
  return (
    <SecretPage
      key={route.stored.id}
      service={route.service}
      secret={route.stored}
      tab={route.tab}
    />
  );
}

/**
 * The page that creates a secret of the service at `:serviceId`, named after the `name` search parameter when there is
 * one, with the allowed origins the service lists for that name.
 */
export function NewHttpRequestSecretPage() {
  const [searchParams] = useSearchParams();

  return (
    <RouteServiceGate>
      {(service) => (
        <SecretPage
          service={service}
          secret={undefined}
          initialName={searchParams.get("name") ?? ""}
          tab={undefined}
        />
      )}
    </RouteServiceGate>
  );
}

type SecretPageProps = {
  service: HttpService;
  secret: StoredHttpRequestSecret | undefined;
  initialName?: string;
  tab: string | undefined;
};

/** A secret without a value starts from the origins its service lists for its name. */
function SecretPage({
  service,
  secret,
  initialName = "",
  tab,
}: SecretPageProps) {
  const name = secret?.name ?? initialName;
  const form = useHttpRequestSecretForm({
    serviceId: service.id,
    secret,
    initialName,
    initialAllowedHosts: service.secrets?.find((detail) => detail.name === name)
      ?.allowed_hosts,
  });
  const [deleteSecret] = useDeleteHttpRequestSecretMutation();

  return (
    <HttpRequestValuePage
      kind="secret"
      service={service}
      stored={secret}
      tabSegment={tab}
      form={form}
      onDelete={(stored) =>
        deleteSecret({ serviceId: service.id, id: stored.id }).unwrap()
      }
    >
      <HttpRequestSecretFields storedAllowedHosts={form.storedAllowedHosts} />
    </HttpRequestValuePage>
  );
}
