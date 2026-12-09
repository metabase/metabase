import type { ReactNode } from "react";
import { c, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { useHasTokenFeature } from "metabase/common/hooks";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { useGetAdminSettingsDetailsQuery } from "metabase/settings";
import { Alert, Group, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  HttpService,
  HttpServiceSecretDetail,
  HttpServiceVariableDetail,
  IconName,
} from "metabase-types/api";

import {
  DefinitionItem,
  DefinitionSection,
  DescriptionRow,
  TemplateCode,
} from "../HttpDefinitionParts";
import {
  HEADER_ICON_NAME,
  HttpRequestEntryList,
  HttpTimeoutRow,
} from "../HttpRequestDefinition";
import { getHttpRequestValueCopy } from "../HttpRequestValueTable";
import { HttpResponseDefinition } from "../HttpResponseDefinition";

type HttpServiceDefinitionProps = {
  service: HttpService;
};

/**
 * The definition of `service`: the part of the request every action of it sends, the details of its secrets and
 * variables, and how its actions read the response.
 */
export function HttpServiceDefinition({ service }: HttpServiceDefinitionProps) {
  const { request } = service;

  return (
    <Stack gap="2.5rem">
      <DefinitionSection label={t`Description`}>
        <MetadataCard>
          <DescriptionRow description={service.description} />
        </MetadataCard>
      </DefinitionSection>
      <DefinitionSection
        label={t`URL`}
        description={t`The root of every action's URL: each action adds its path after it. The scheme and host must be literal or come from a variable.`}
      >
        <MetadataCard>
          <MetadataRow icon="globe">
            <TemplateCode>{request.url}</TemplateCode>
          </MetadataRow>
        </MetadataCard>
      </DefinitionSection>
      <DefinitionSection
        label={t`Headers`}
        description={t`Sent by every action, before its own. An action's header of the same name replaces one of these.`}
      >
        <MetadataCard withConnector={false}>
          <HttpRequestEntryList
            entries={request.headers}
            icon={HEADER_ICON_NAME}
            emptyMessage={t`No headers`}
          />
        </MetadataCard>
      </DefinitionSection>
      <DefinitionSection
        label={t`Timeout`}
        description={t`How long to wait for the response, up to 30s. An action can set its own.`}
      >
        <MetadataCard>
          <HttpTimeoutRow timeoutMs={request.timeout_ms} />
        </MetadataCard>
      </DefinitionSection>
      <IdentitySection isOn={request.sign_identity === true} />
      <DefinitionSection
        label={t`Secrets`}
        description={t`Details of the secrets the service or its actions use, as {{secrets.name}}: what each is, and the origins the form that sets it starts with. Their values are set on the Secrets tab.`}
      >
        <DetailList
          details={service.secrets ?? []}
          icon={getHttpRequestValueCopy("secret").icon}
          emptyMessage={t`No secret details`}
          renderRows={(secret) => (
            <AllowedOriginRows origins={secret.allowed_hosts ?? []} />
          )}
        />
      </DefinitionSection>
      <DefinitionSection
        label={t`Variables`}
        description={t`Details of the variables the service or its actions use, as {{variables.name}}: what each is, and the default the actions use while it isn't set. Their values are set on the Variables tab.`}
      >
        <DetailList
          details={service.variables ?? []}
          icon={getHttpRequestValueCopy("variable").icon}
          emptyMessage={t`No variable details`}
          renderRows={(variable) => (
            <VariableDefaultRow defaultValue={variable.default} />
          )}
        />
      </DefinitionSection>
      <HttpResponseDefinition response={service.response} />
    </Stack>
  );
}

type DetailListProps<
  Detail extends HttpServiceSecretDetail | HttpServiceVariableDetail,
> = {
  details: readonly Detail[];
  icon: IconName;
  emptyMessage: string;
  /** The rows of the field its kind adds. */
  renderRows: (detail: Detail) => ReactNode;
};

/** A card of each secret's or variable's description and the field its kind adds, under its name. */
function DetailList<
  Detail extends HttpServiceSecretDetail | HttpServiceVariableDetail,
>({ details, icon, emptyMessage, renderRows }: DetailListProps<Detail>) {
  if (details.length === 0) {
    return (
      <MetadataCard>
        <MetadataRow icon={icon} muted>
          {emptyMessage}
        </MetadataRow>
      </MetadataCard>
    );
  }
  return (
    <Stack gap="md">
      {details.map((detail) => (
        <DefinitionItem key={detail.name} label={detail.name}>
          <DescriptionRow description={detail.description} />
          {renderRows(detail)}
        </DefinitionItem>
      ))}
    </Stack>
  );
}

function AllowedOriginRows({ origins }: { origins: readonly string[] }) {
  if (origins.length === 0) {
    return (
      <MetadataRow icon="globe" muted>
        {t`No allowed origins`}
      </MetadataRow>
    );
  }
  return origins.map((origin) => (
    <MetadataRow key={origin} icon="globe">
      <TemplateCode>{origin}</TemplateCode>
    </MetadataRow>
  ));
}

function VariableDefaultRow({
  defaultValue,
}: {
  defaultValue: string | undefined;
}) {
  if (defaultValue === undefined) {
    return (
      <MetadataRow icon="bookmark" muted>
        {t`No default`}
      </MetadataRow>
    );
  }
  return (
    <MetadataRow icon="bookmark">
      {c("{0} is the default of a variable")
        .jt`Default: ${<TemplateCode key="default">{defaultValue}</TemplateCode>}`}
    </MetadataRow>
  );
}

type IdentitySectionProps = {
  isOn: boolean;
};

/**
 * Whether every action's request sends the user's identity and, while it does, what keeps this instance from signing
 * it and who to send it to.
 */
function IdentitySection({ isOn }: IdentitySectionProps) {
  return (
    <DefinitionSection
      label={t`Identity`}
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP header name
      description={t`Adds an X-Metabase-Identity header to every action's request: a token that says who the user is, signed with the JWT SSO secret.`}
    >
      <MetadataCard>
        <MetadataRow icon="person" muted={!isOn}>
          {isOn
            ? t`Sends the user's identity`
            : t`Doesn't send the user's identity`}
        </MetadataRow>
      </MetadataCard>
      {isOn && <IdentityNotes />}
    </DefinitionSection>
  );
}

type IdentitySetup = {
  message: string;
  hasSettingsLink: boolean;
};

/**
 * What stops this instance from sending the user's identity, which the JWT SSO secret signs: JWT SSO missing from the
 * plan, or its secret not set. Undefined when nothing does, and while the settings load.
 */
function useIdentitySetup(): IdentitySetup | undefined {
  const hasJwtFeature = useHasTokenFeature("sso_jwt");
  const { data: settings, isLoading } = useGetAdminSettingsDetailsQuery(
    undefined,
    { skip: !hasJwtFeature },
  );
  if (!hasJwtFeature) {
    return {
      message: t`Sending the user's identity requires JWT SSO, which isn't available on your plan.`,
      hasSettingsLink: false,
    };
  }
  // /api/setting masks a stored secret and leaves out one that an env var sets
  const sharedSecret = settings?.["jwt-shared-secret"];
  const isSecretSet =
    Boolean(sharedSecret?.value) || (sharedSecret?.is_env_setting ?? false);
  if (isLoading || isSecretSet) {
    return undefined;
  }
  return {
    message: t`Sending the user's identity requires the JWT SSO secret, which isn't set.`,
    hasSettingsLink: true,
  };
}

/** Only a service that sends the identity renders it, so only its page reads the settings. */
function IdentityNotes() {
  const setup = useIdentitySetup();
  const applicationName = useSelector(getApplicationName);

  return (
    <>
      {setup !== undefined && (
        <Group gap="md">
          <Text>{setup.message}</Text>
          {setup.hasSettingsLink && (
            <Link to={Urls.jwtAuthenticationSettings()} variant="brand">
              {t`JWT SSO settings`}
            </Link>
          )}
        </Group>
      )}
      <Alert color="warning" icon={<Icon name="warning" />}>
        {t`Any service that holds the JWT SSO secret can create ${applicationName} logins for anyone, admins included. Only send the identity to services that already hold it, such as your own backend that issues login tokens.`}
      </Alert>
    </>
  );
}
