import { useDisclosure } from "@mantine/hooks";
import type { Ref } from "react";
import { c, msgid, ngettext, t } from "ttag";

import CS from "metabase/css/core/index.css";
import {
  Box,
  Button,
  Card,
  Collapse,
  Group,
  Icon,
  List,
  Stack,
  Text,
  Title,
  UnstyledButton,
} from "metabase/ui";
import type { OAuthGrant, OAuthGrantScope } from "metabase-types/api";

import {
  type ConnectedAppDetail,
  ConnectedAppDetails,
  formatConnectedDate,
  getRedirectDetails,
} from "../ConnectedAppDetails";
import { getAppName } from "../utils";

type ConnectedAppCardProps = {
  grant: OAuthGrant;
  /** The client id of the app whose access is being revoked, if any. */
  revokingClientId: OAuthGrant["client_id"] | undefined;
  onRevoke: (grant: OAuthGrant) => void;
  revokeButtonRef: Ref<HTMLButtonElement>;
};

export function ConnectedAppCard({
  grant,
  revokingClientId,
  onRevoke,
  revokeButtonRef,
}: ConnectedAppCardProps) {
  const name = getAppName(grant.client_name);
  const connectedOn = formatConnectedDate(grant.connected_at);
  return (
    <Card p="lg" radius="sm" withBorder data-testid="connected-app">
      <Stack gap="lg">
        <Group justify="space-between" align="baseline" gap="xs xl">
          <Title order={4} miw={0} className={CS.textWrap}>
            {name}
          </Title>
          <Text c="text-secondary">
            {c("{0} is the date the app was connected")
              .t`Connected ${connectedOn}`}
          </Text>
        </Group>
        <ConnectedAppDetails
          details={[
            ...getRedirectDetails(grant.redirects_to),
            ...getAccessDetails(name, grant.scopes),
          ]}
        />
        <Box>
          <Button
            ref={revokeButtonRef}
            loading={revokingClientId === grant.client_id}
            disabled={revokingClientId != null}
            aria-label={t`Revoke access for ${name}`}
            onClick={() => onRevoke(grant)}
          >
            {t`Revoke access`}
          </Button>
        </Box>
      </Stack>
    </Card>
  );
}

/** The access row, or no row for an app that holds no scopes. */
function getAccessDetails(
  appName: string,
  scopes: OAuthGrantScope[],
): ConnectedAppDetail[] {
  return scopes.length === 0
    ? []
    : [
        {
          label: t`Access`,
          value: <AppAccess appName={appName} scopes={scopes} />,
        },
      ];
}

type AppAccessProps = {
  appName: string;
  scopes: OAuthGrantScope[];
};

/** What an app may do: full access alone, flagged, when it has it, else its permissions behind a count that expands. */
function AppAccess({ appName, scopes }: AppAccessProps) {
  const [opened, { toggle }] = useDisclosure(false);
  const fullAccess = scopes.find((scope) => scope.full_access);
  const count = scopes.length;

  if (fullAccess) {
    return (
      <Group gap="xs" wrap="nowrap" align="baseline">
        <Icon name="warning" c="feedback-warning" />
        <Text>{fullAccess.description}</Text>
      </Group>
    );
  }

  return (
    <>
      <UnstyledButton
        aria-expanded={opened}
        aria-label={ngettext(
          msgid`${count} permission for ${appName}`,
          `${count} permissions for ${appName}`,
          count,
        )}
        c="core-brand"
        onClick={toggle}
      >
        <Group gap="xs">
          {ngettext(msgid`${count} permission`, `${count} permissions`, count)}
          <Icon name={opened ? "chevronup" : "chevrondown"} aria-hidden />
        </Group>
      </UnstyledButton>
      <Collapse expanded={opened}>
        <List mt="xs">
          {scopes.map(({ scope, description }) => (
            <List.Item key={scope}>{description}</List.Item>
          ))}
        </List>
      </Collapse>
    </>
  );
}
