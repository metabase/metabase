import { useDisclosure } from "@mantine/hooks";
import type { Ref } from "react";
import { msgid, ngettext, t } from "ttag";

import CS from "metabase/css/core/index.css";
import {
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

import { ConnectedAppDetails } from "../ConnectedAppDetails";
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
  return (
    <Card px="lg" py="md" radius="sm" withBorder data-testid="connected-app">
      <Stack gap="sm">
        <Group justify="space-between" align="flex-start" wrap="nowrap">
          <Stack gap="xs" miw={0}>
            <Title order={4} fz="md" className={CS.textWrap}>
              {name}
            </Title>
            <ConnectedAppDetails
              redirectsTo={grant.redirects_to}
              connectedAt={grant.connected_at}
            />
          </Stack>
          <Button
            ref={revokeButtonRef}
            flex="none"
            loading={revokingClientId === grant.client_id}
            disabled={revokingClientId != null}
            aria-label={t`Revoke access for ${name}`}
            onClick={() => onRevoke(grant)}
          >
            {t`Revoke access`}
          </Button>
        </Group>
        <AppPermissions appName={name} scopes={grant.scopes} />
      </Stack>
    </Card>
  );
}

type AppPermissionsProps = {
  appName: string;
  scopes: OAuthGrantScope[];
};

/** What an app may do: full access alone, flagged, when it has it, else every permission behind a count that expands. */
function AppPermissions({ appName, scopes }: AppPermissionsProps) {
  const [opened, { toggle }] = useDisclosure(false);
  const fullAccess = scopes.find((scope) => scope.full_access);
  const count = scopes.length;

  if (fullAccess) {
    return (
      <Group gap="xs" wrap="nowrap">
        <Icon name="warning" c="feedback-warning" />
        <Text>{fullAccess.description}</Text>
      </Group>
    );
  }

  if (count === 0) {
    return null;
  }

  return (
    <div>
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
    </div>
  );
}
