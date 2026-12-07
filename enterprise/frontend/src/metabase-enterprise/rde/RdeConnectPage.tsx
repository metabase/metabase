/* eslint-disable metabase/no-literal-metabase-strings -- Metabase Code is the name of the companion app. */
import { useClipboard, useWindowEvent } from "@mantine/hooks";
import { useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { useDeleteApiKeyMutation } from "metabase/admin/settings/api/api-key";
import { Link, useSearchParams } from "metabase/router";
import { useUpdateSettingMutation } from "metabase/settings";
import {
  Alert,
  Anchor,
  Badge,
  Button,
  Card,
  Code,
  Group,
  List,
  Loader,
  Stack,
  Switch,
  Text,
  Title,
} from "metabase/ui";
import {
  type RdeConnectionSummary,
  useCreateRdeConnectionTicketMutation,
  useGetRdeConnectionSummaryQuery,
} from "metabase-enterprise/api/rde";

import {
  getConnectionCallback,
  getConnectionLink,
  getLoopbackConnectionLink,
  launchConnection,
} from "./connection";

function ConnectionAssets({ summary }: { summary: RdeConnectionSummary }) {
  const { databases, git_sync, llm_provider } = summary;
  const databaseCount = databases.length;
  const model =
    llm_provider && `${llm_provider.provider}/${llm_provider.model}`;

  return (
    <Stack gap="md">
      <div>
        <Text fw={600}>{t`Instance and new Administrator API key`}</Text>
        <Text>{summary.site_name}</Text>
        <Text>{summary.site_url}</Text>
        <Text c="text-secondary">{t`Signed in as ${summary.user_email}`}</Text>
      </div>
      <div>
        <Text fw={600}>{t`Enterprise licence`}</Text>
        <Text>
          {summary.has_licence_token ? t`Included` : t`None configured`}
        </Text>
      </div>
      <div>
        <Text fw={600}>{t`AI model credential`}</Text>
        <Text>
          {model ? t`Included (${model})` : t`Not configured on this instance`}
        </Text>
      </div>
      <div>
        <Text fw={600}>{t`Content and Git repository`}</Text>
        <Text>
          {git_sync.enabled && git_sync.url
            ? t`Git sync: ${git_sync.url} (${git_sync.branch ?? t`default branch`})`
            : t`Content export via serialization`}
        </Text>
      </div>
      <div>
        <Text fw={600}>{t`Databases`}</Text>
        <Text>
          {ngettext(
            msgid`${databaseCount} database`,
            `${databaseCount} databases`,
            databaseCount,
          )}
        </Text>
        {databaseCount > 0 && (
          <List mt="xs" spacing="xs" listStyleType="none">
            {databases.map((database) => (
              <List.Item key={database.id}>
                <Group gap="sm">
                  <Text>{database.name}</Text>
                  <Badge variant="light">
                    {database.workspaces ? t`Workspace` : t`Direct connection`}
                  </Badge>
                </Group>
              </List.Item>
            ))}
          </List>
        )}
      </div>
    </Stack>
  );
}

function ConnectionKeys({
  apiKeys,
}: {
  apiKeys: RdeConnectionSummary["api_keys"];
}) {
  const [deleteKey, deletion] = useDeleteApiKeyMutation();

  return (
    <Card withBorder padding="lg">
      <Stack gap="md">
        <Title order={2}>{t`Metabase Code API keys`}</Title>
        {apiKeys.length === 0 && (
          <Text c="text-secondary">{t`No Metabase Code API keys yet.`}</Text>
        )}
        {deletion.isError && (
          <Alert
            color="error"
            role="alert"
          >{t`Couldn't revoke the API key.`}</Alert>
        )}
        {apiKeys.map((key) => (
          <Group key={key.id} justify="space-between" align="center">
            <Stack gap="xs">
              <Text fw={600}>{key.name}</Text>
              <Group gap="sm">
                <Code>{key.masked_key}</Code>
                <Text
                  c="text-secondary"
                  size="sm"
                  component="time"
                  dateTime={key.created_at}
                >
                  {new Date(key.created_at).toLocaleDateString()}
                </Text>
              </Group>
            </Stack>
            <Button
              variant="default"
              color="negative"
              disabled={deletion.isLoading}
              loading={deletion.isLoading && deletion.originalArgs === key.id}
              onClick={() => void deleteKey(key.id)}
            >
              {t`Revoke`}
            </Button>
          </Group>
        ))}
      </Stack>
    </Card>
  );
}

export function RdeConnectPage() {
  const [searchParams] = useSearchParams();
  const state = searchParams.get("state");
  const callback = getConnectionCallback(searchParams.get("callback"));
  const incoming =
    searchParams.get("connect") === "1" ||
    searchParams.has("state") ||
    searchParams.has("callback");
  const {
    data: summary,
    isLoading,
    isFetching,
    refetch,
  } = useGetRdeConnectionSummaryQuery(undefined, {
    refetchOnMountOrArgChange: true,
  });
  useWindowEvent("focus", () => void refetch());
  const [createTicket, ticketRequest] = useCreateRdeConnectionTicketMutation();
  const [updateSetting, updateRequest] = useUpdateSettingMutation();
  const [connectionLink, setConnectionLink] = useState<string | null>(null);
  const clipboard = useClipboard();

  const handleConnect = async () => {
    if (!summary?.handoff_enabled || callback.type === "invalid") {
      return;
    }

    const result = await createTicket();
    if (!result.data) {
      return;
    }

    const deepLink = getConnectionLink(result.data, state);
    ticketRequest.reset();

    if (callback.type === "loopback") {
      launchConnection(
        getLoopbackConnectionLink(callback.url, result.data, state),
      );
    } else {
      setConnectionLink(deepLink);
      launchConnection(deepLink);
    }
  };

  return (
    <Stack gap="lg" maw={720}>
      <Title order={1}>{t`Metabase Code`}</Title>
      {isLoading && <Loader aria-label={t`Loading connection settings`} />}
      {!isLoading && !summary && (
        <Alert
          color="error"
          role="alert"
        >{t`Couldn't load Metabase Code settings.`}</Alert>
      )}
      {summary && (
        <>
          <Card withBorder padding="lg">
            <Stack gap="md">
              {connectionLink && summary.handoff_enabled ? (
                <>
                  <Title order={2}>{t`Launched Metabase Code`}</Title>
                  <Group>
                    <Anchor
                      href={connectionLink}
                    >{t`Open Metabase Code again`}</Anchor>
                    <Button
                      variant="default"
                      onClick={() => clipboard.copy(connectionLink)}
                    >
                      {clipboard.copied ? t`Copied` : t`Copy connection link`}
                    </Button>
                    <Button
                      variant="subtle"
                      onClick={() => setConnectionLink(null)}
                    >{t`Done`}</Button>
                  </Group>
                </>
              ) : (
                <>
                  <Title order={2}>{t`Connect to Metabase Code`}</Title>
                  {incoming && (
                    <Alert role="status">{t`Metabase Code is requesting a connection to this instance.`}</Alert>
                  )}
                  {callback.type === "invalid" && (
                    <Alert
                      color="error"
                      role="alert"
                    >{t`This connection request contains an invalid callback URL.`}</Alert>
                  )}
                  {ticketRequest.isError && (
                    <Alert
                      color="error"
                      role="alert"
                    >{t`Couldn't create a connection ticket. Try again.`}</Alert>
                  )}
                  <ConnectionAssets summary={summary} />
                  <Group>
                    <Button
                      disabled={
                        !summary.handoff_enabled ||
                        callback.type === "invalid" ||
                        updateRequest.isLoading ||
                        isFetching
                      }
                      loading={ticketRequest.isLoading}
                      onClick={() => void handleConnect()}
                    >
                      {t`Connect Metabase Code`}
                    </Button>
                    <Button
                      component={Link}
                      to="/"
                      variant="subtle"
                    >{t`Cancel`}</Button>
                  </Group>
                </>
              )}
            </Stack>
          </Card>
          <Card withBorder padding="lg">
            <Stack gap="md">
              <Switch
                label={t`Enable Metabase Code handoff`}
                checked={summary.handoff_enabled}
                disabled={updateRequest.isLoading || isFetching}
                onChange={({ currentTarget }) => {
                  setConnectionLink(null);
                  void updateSetting({
                    key: "metabase-code-handoff-enabled",
                    value: currentTarget.checked,
                  });
                }}
              />
              {updateRequest.isError && (
                <Alert
                  color="error"
                  role="alert"
                >{t`Couldn't update the handoff setting.`}</Alert>
              )}
            </Stack>
          </Card>
          <ConnectionKeys apiKeys={summary.api_keys} />
        </>
      )}
    </Stack>
  );
}
