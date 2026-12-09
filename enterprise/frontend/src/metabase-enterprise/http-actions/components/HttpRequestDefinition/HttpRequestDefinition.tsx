import { type ReactNode, useMemo } from "react";
import { c, t } from "ttag";
import _ from "underscore";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { MetadataRowLink } from "metabase/common/data-studio/components/AboutSidebar/MetadataRowLink";
import { Alert, Badge, Icon, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useListHttpRequestSecretsQuery,
  useListHttpRequestVariablesQuery,
} from "metabase-enterprise/api";
import type {
  HttpActionRequest,
  HttpService,
  IconName,
} from "metabase-types/api";

import {
  HTTP_SERVICE_ICON_NAME,
  getRequestTemplates,
  getVariableDefaults,
  scanPlaceholders,
} from "../../utils";
import {
  DefinitionSection,
  NamedValueRow,
  TemplateCode,
  ValueSourceBadge,
} from "../HttpDefinitionParts";
import {
  HttpRequestValueStatusBadge,
  getHttpRequestValueCopy,
  getSetNames,
} from "../HttpRequestValueTable";

import { HttpRequestBody } from "./HttpRequestBody";
import { HttpRequestEntryList } from "./HttpRequestEntryList";
import { HttpTimeoutRow } from "./HttpTimeoutRow";

export const HEADER_ICON_NAME = "label" satisfies IconName;

type HttpRequestDefinitionProps = {
  /** The action's part of the request. */
  request: HttpActionRequest;
  /** The service the action calls; undefined when it's missing. */
  service: HttpService | undefined;
};

/**
 * The action's part of `request`, after what its service gives: the service's URL before the path, and its headers
 * before the action's.
 */
export function HttpRequestDefinition({
  request,
  service,
}: HttpRequestDefinitionProps) {
  const serviceId = service?.id;
  const { data: secretList } = useListHttpRequestSecretsQuery(
    serviceId ?? skipToken,
  );
  const { data: variableList } = useListHttpRequestVariablesQuery(
    serviceId ?? skipToken,
  );
  const replacedHeaderNames = useMemo(
    () =>
      new Set(
        Object.keys(request.headers ?? {}).map((name) => name.toLowerCase()),
      ),
    [request.headers],
  );
  const usedNames = useMemo(() => {
    const actionNames = scanPlaceholders(getRequestTemplates(request));
    const serviceNames = scanPlaceholders([
      service?.request.url ?? "",
      ...Object.entries(service?.request.headers ?? {})
        .filter(([name]) => !replacedHeaderNames.has(name.toLowerCase()))
        .map(([, value]) => value),
    ]);
    return {
      secrets: _.union(serviceNames.secrets, actionNames.secrets),
      variables: _.union(serviceNames.variables, actionNames.variables),
    };
  }, [request, service, replacedHeaderNames]);
  const variableDefaults = useMemo(
    () => (service !== undefined ? getVariableDefaults(service) : new Map()),
    [service],
  );
  const setSecretNames = getSetNames(secretList);
  const setVariableNames = getSetNames(variableList);
  const path = request.path ?? "";

  return (
    <Stack gap="2.5rem">
      <ServiceSection service={service} />
      <DefinitionSection
        label={t`Request`}
        description={t`Sent from the server, not the browser, to the service's URL followed by the path.`}
      >
        <MetadataCard>
          <MetadataRow icon="send">{request.method}</MetadataRow>
          {service !== undefined && (
            <MetadataRow
              icon="globe"
              rightSection={<ValueSourceBadge source="service" />}
            >
              <TemplateCode>{service.request.url}</TemplateCode>
            </MetadataRow>
          )}
          <MetadataRow icon="link" muted={path === ""}>
            {path !== "" ? <TemplateCode>{path}</TemplateCode> : t`No path`}
          </MetadataRow>
        </MetadataCard>
      </DefinitionSection>
      <DefinitionSection label={t`Query parameters`}>
        <MetadataCard withConnector={false}>
          <HttpRequestEntryList
            entries={request.query}
            icon="filter"
            emptyMessage={t`No query parameters`}
          />
        </MetadataCard>
      </DefinitionSection>
      <DefinitionSection
        label={t`Headers`}
        description={t`Sent after the service's. A header of the same name replaces the service's.`}
      >
        <MetadataCard withConnector={false}>
          <ServiceHeaderRows
            headers={service?.request.headers ?? {}}
            replacedNames={replacedHeaderNames}
          />
          <HttpRequestEntryList
            entries={request.headers}
            icon={HEADER_ICON_NAME}
            emptyMessage={t`No headers of its own`}
          />
        </MetadataCard>
      </DefinitionSection>
      <HttpRequestBody method={request.method} body={request.body} />
      <DefinitionSection
        label={t`Timeout`}
        description={t`How long to wait for the response, up to 30s. Without one, the service's.`}
      >
        <MetadataCard>
          <HttpTimeoutRow
            timeoutMs={request.timeout_ms}
            serviceTimeoutMs={service?.request.timeout_ms}
          />
        </MetadataCard>
      </DefinitionSection>
      {service !== undefined && (
        <>
          <UsedNamesSection
            label={t`Secrets`}
            description={c(
              "{0} is a link to the service's Secrets tab that reads 'its Secrets tab'",
            )
              .jt`The secrets the request uses, as {{secrets.name}} in a header, with the service's. Their values are set on the service's page, on ${(
              <Link
                key="secrets"
                to={Urls.dataStudioService(service.id, "secrets")}
                variant="brand"
              >
                {t`its Secrets tab`}
              </Link>
            )}.`}
            icon={getHttpRequestValueCopy("secret").icon}
            emptyMessage={t`No secrets`}
            names={usedNames.secrets}
            isSet={(name) => setSecretNames?.has(name)}
          />
          <UsedNamesSection
            label={t`Variables`}
            description={c(
              "{0} is a link to the service's Variables tab that reads 'its Variables tab'",
            )
              .jt`The variables the request uses, as {{variables.name}}, with the service's. Their values are set on the service's page, on ${(
              <Link
                key="variables"
                to={Urls.dataStudioService(service.id, "variables")}
                variant="brand"
              >
                {t`its Variables tab`}
              </Link>
            )}.`}
            icon={getHttpRequestValueCopy("variable").icon}
            emptyMessage={t`No variables`}
            names={usedNames.variables}
            isSet={(name) =>
              setVariableNames === undefined
                ? undefined
                : setVariableNames.has(name) || variableDefaults.has(name)
            }
          />
        </>
      )}
    </Stack>
  );
}

function ServiceSection({ service }: { service: HttpService | undefined }) {
  if (service === undefined) {
    return (
      <Alert color="error" icon={<Icon name="warning" />} flex="none">
        {t`This action's service is missing, so it can't run.`}
      </Alert>
    );
  }
  return (
    <DefinitionSection label={t`Service`}>
      <MetadataCard>
        <MetadataRow icon={HTTP_SERVICE_ICON_NAME}>
          <MetadataRowLink to={Urls.dataStudioService(service.id)}>
            {service.name}
          </MetadataRowLink>
        </MetadataRow>
        {service.description !== null && service.description !== undefined && (
          <MetadataRow icon="document">{service.description}</MetadataRow>
        )}
      </MetadataCard>
    </DefinitionSection>
  );
}

type ServiceHeaderRowsProps = {
  headers: Record<string, string>;
  /** The names of the action's headers, lowercased. */
  replacedNames: ReadonlySet<string>;
};

/** The rows of the service's headers, each marked when a header of the action replaces it. */
function ServiceHeaderRows({ headers, replacedNames }: ServiceHeaderRowsProps) {
  return Object.entries(headers).map(([name, value]) => (
    <NamedValueRow
      key={name}
      icon={HEADER_ICON_NAME}
      name={name}
      value={value}
      rightSection={
        replacedNames.has(name.toLowerCase()) ? (
          <Badge variant="light" color="neutral">
            {t`Replaced by the action's`}
          </Badge>
        ) : (
          <ValueSourceBadge source="service" />
        )
      }
    />
  ));
}

type UsedNamesSectionProps = {
  label: string;
  description: ReactNode;
  icon: IconName;
  emptyMessage: string;
  names: string[];
  /** Whether a name has a value on this instance; undefined while that loads. */
  isSet: (name: string) => boolean | undefined;
};

function UsedNamesSection({
  label,
  description,
  icon,
  emptyMessage,
  names,
  isSet,
}: UsedNamesSectionProps) {
  return (
    <DefinitionSection label={label} description={description}>
      <MetadataCard withConnector={false}>
        {names.length > 0 ? (
          names.map((name) => {
            const set = isSet(name);
            return (
              <MetadataRow
                key={name}
                icon={icon}
                rightSection={
                  set !== undefined && (
                    <HttpRequestValueStatusBadge isSet={set} />
                  )
                }
              >
                {name}
              </MetadataRow>
            );
          })
        ) : (
          <MetadataRow icon={icon} muted>
            {emptyMessage}
          </MetadataRow>
        )}
      </MetadataCard>
    </DefinitionSection>
  );
}
