/* eslint-disable metabase/no-literal-metabase-strings -- Metabase Code is the name of the companion app. */
import { useWindowEvent } from "@mantine/hooks";
import { useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { useDeleteApiKeyMutation } from "metabase/admin/settings/api/api-key";
import { useSearchParams } from "metabase/router";
import { useUpdateSettingMutation } from "metabase/settings";
import {
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Group,
  List,
  Loader,
  Modal,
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
  const [dialogOpen, setDialogOpen] = useState(incoming);
  const [redirecting, setRedirecting] = useState(false);

  const closeDialog = () => {
    setDialogOpen(false);
    setRedirecting(false);
    ticketRequest.reset();
  };

  const handleConnect = async () => {
    if (
      !summary?.handoff_enabled ||
      callback.type === "invalid" ||
      ticketRequest.isLoading
    ) {
      return;
    }

    const result = await createTicket();
    if (!result.data) {
      return;
    }

    setRedirecting(true);
    ticketRequest.reset();

    if (callback.type === "loopback") {
      launchConnection(
        getLoopbackConnectionLink(callback.url, result.data, state),
      );
    } else {
      launchConnection(getConnectionLink(result.data, state));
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
              <Title order={2}>{t`Connect to Metabase Code`}</Title>
              {callback.type === "invalid" && (
                <Alert
                  color="error"
                  role="alert"
                >{t`This connection request contains an invalid callback URL.`}</Alert>
              )}
              <Button
                disabled={
                  !summary.handoff_enabled ||
                  callback.type === "invalid" ||
                  updateRequest.isLoading
                }
                onClick={() => setDialogOpen(true)}
              >{t`Connect Metabase Code`}</Button>
              <ConnectionAssets summary={summary} />
              <Modal
                opened={
                  dialogOpen &&
                  summary.handoff_enabled &&
                  callback.type !== "invalid"
                }
                onClose={closeDialog}
                closeOnClickOutside={!ticketRequest.isLoading}
                closeOnEscape={!ticketRequest.isLoading}
                withCloseButton={!ticketRequest.isLoading}
                title={
                  redirecting
                    ? t`Opening Metabase Code`
                    : t`Connect Metabase Code?`
                }
              >
                {redirecting ? (
                  <Stack>
                    <Text role="status">
                      {callback.type === "loopback"
                        ? t`Redirecting to your local setup page…`
                        : t`Your browser has been asked to open Metabase Code. If prompted, choose Open to continue in the desktop app.`}
                    </Text>
                    <Modal.Footer>
                      <Button
                        variant="subtle"
                        onClick={closeDialog}
                      >{t`Done`}</Button>
                      <Button
                        onClick={() => setRedirecting(false)}
                      >{t`Try again`}</Button>
                    </Modal.Footer>
                  </Stack>
                ) : (
                  <Stack>
                    <Text>{t`Allow Metabase Code to connect to ${summary.site_name} and migrate its content?`}</Text>
                    <Text c="text-secondary">{t`This grants administrator access and shares the configured licence, AI key, Git credentials, and database connection details, including passwords.`}</Text>
                    {ticketRequest.isError && (
                      <Alert
                        color="error"
                        role="alert"
                      >{t`Couldn't create a connection ticket. Try again.`}</Alert>
                    )}
                    <Modal.Footer>
                      <Button
                        variant="subtle"
                        disabled={ticketRequest.isLoading}
                        onClick={closeDialog}
                      >{t`Cancel`}</Button>
                      <Button
                        loading={ticketRequest.isLoading}
                        onClick={() => void handleConnect()}
                      >{t`Allow and continue`}</Button>
                    </Modal.Footer>
                  </Stack>
                )}
              </Modal>
            </Stack>
          </Card>
          <Card withBorder padding="lg">
            <Stack gap="md">
              <Switch
                label={t`Enable Metabase Code handoff`}
                checked={summary.handoff_enabled}
                disabled={updateRequest.isLoading || isFetching}
                onChange={({ currentTarget }) => {
                  closeDialog();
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
