import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useParams, useSearchParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useDeleteHttpRequestSecretMutation,
  useGetHttpRequestSecretQuery,
} from "metabase-enterprise/api";
import type { HttpService, StoredHttpRequestSecret } from "metabase-types/api";

import {
  HttpRequestSecretFields,
  getSetAllowedHosts,
  useHttpRequestSecretForm,
} from "../../components/HttpRequestSecretForm";

import { HttpRequestValuePage } from "./HttpRequestValuePage";
import { useRouteService } from "./use-route-service";

/** The page of the secret at `:serviceId/secrets/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestSecretPage() {
  const params = useParams<{ id: string; tab?: string }>();
  const secretId = Urls.extractEntityId(params.id);
  const service = useRouteService();
  const secret = useGetHttpRequestSecretQuery(
    service.serviceId !== undefined && secretId !== undefined
      ? { serviceId: service.serviceId, id: secretId }
      : skipToken,
  );

  if (service.currentData === undefined || secret.currentData === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={service.isFetching || secret.isFetching}
          error={
            service.serviceId === undefined || secretId === undefined
              ? t`Secret not found.`
              : (service.error ?? secret.error)
          }
        />
      </Center>
    );
  }
  return (
    <SecretPage
      key={secret.currentData.id}
      service={service.currentData}
      secret={secret.currentData}
      tab={params.tab}
    />
  );
}

/**
 * The page that creates a secret of the service at `:serviceId`, named after the `name` search parameter when there is
 * one, with the allowed origins the service lists for that name.
 */
export function NewHttpRequestSecretPage() {
  const [searchParams] = useSearchParams();
  const { currentData: service, isFetching, error } = useRouteService();

  if (service === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isFetching} error={error} />
      </Center>
    );
  }
  return (
    <SecretPage
      service={service}
      secret={undefined}
      initialName={searchParams.get("name") ?? ""}
      tab={undefined}
    />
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
      <HttpRequestSecretFields
        storedAllowedHosts={getSetAllowedHosts(secret)}
      />
    </HttpRequestValuePage>
  );
}
