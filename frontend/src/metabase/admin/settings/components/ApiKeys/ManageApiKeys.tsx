import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import ApiKeysEmptyIllustration from "assets/img/api-keys-empty.svg?component";
import { EmptyState } from "metabase/common/components/EmptyState";
import { ForwardRefLink } from "metabase/common/components/Link";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useMetadataToasts } from "metabase/common/hooks";
import { SettingsPageWrapper } from "metabase/settings-components";
import {
  ActionIcon,
  Badge,
  Box,
  Button,
  Card,
  Center,
  Ellipsified,
  Group,
  Icon,
  Menu,
  Text,
  Title,
  Tooltip,
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { formatDateTimeWithUnit } from "metabase/value-formatting";
import type { ApiKey } from "metabase-types/api";

import {
  useListApiKeysQuery,
  usePauseApiKeyMutation,
  useResumeApiKeyMutation,
} from "../../api/api-key";

import { CreateApiKeyModal } from "./CreateApiKeyModal";
import { DeleteApiKeyModal } from "./DeleteApiKeyModal";
import { EditApiKeyModal } from "./EditApiKeyModal";
import S from "./ManageApiKeys.module.css";
import { PauseAllApiKeysModal } from "./PauseAllApiKeysModal";
import { formatMaskedKey } from "./utils";

type Modal = null | "create" | "edit" | "delete" | "pause-all";

const getNodeId = (apiKey: ApiKey) => String(apiKey.id);

function PausedBadge({
  pausedAt,
  pausedBy,
}: {
  pausedAt: string;
  pausedBy: ApiKey["paused_by"];
}) {
  const pausedOn = formatDateTimeWithUnit(pausedAt, "minute");

  return (
    <Tooltip
      label={
        pausedBy
          ? t`Paused on ${pausedOn} by ${pausedBy.common_name}`
          : t`Paused on ${pausedOn}`
      }
    >
      <Badge variant="light" color="warning" flex="0 0 auto">
        {t`Paused`}
      </Badge>
    </Tooltip>
  );
}

function ApiKeyActionsMenu({
  apiKey,
  onEdit,
  onDelete,
}: {
  apiKey: ApiKey;
  onEdit: (apiKey: ApiKey) => void;
  onDelete: (apiKey: ApiKey) => void;
}) {
  const [pauseApiKey] = usePauseApiKeyMutation();
  const [resumeApiKey] = useResumeApiKeyMutation();
  const { sendErrorToast } = useMetadataToasts();

  const handlePause = async () => {
    const { error } = await pauseApiKey(apiKey.id);
    if (error) {
      sendErrorToast(t`Failed to pause API key`);
    }
  };

  const handleResume = async () => {
    const { error } = await resumeApiKey(apiKey.id);
    if (error) {
      sendErrorToast(t`Failed to resume API key`);
    }
  };

  return (
    <Menu shadow="sm" position="bottom-end">
      <Menu.Target>
        <ActionIcon
          variant="subtle"
          aria-label={t`API key actions`}
          onClick={(e) => e.stopPropagation()}
        >
          <Icon name="ellipsis" />
        </ActionIcon>
      </Menu.Target>
      <Menu.Dropdown onClick={(e) => e.stopPropagation()}>
        <Menu.Item
          leftSection={<Icon name="pencil" />}
          onClick={() => onEdit(apiKey)}
        >
          {t`Edit`}
        </Menu.Item>
        {apiKey.paused_at ? (
          <Menu.Item leftSection={<Icon name="play" />} onClick={handleResume}>
            {t`Resume`}
          </Menu.Item>
        ) : (
          <Menu.Item leftSection={<Icon name="pause" />} onClick={handlePause}>
            {t`Pause`}
          </Menu.Item>
        )}
        <Menu.Item
          leftSection={<Icon name="trash" />}
          onClick={() => onDelete(apiKey)}
        >
          {t`Delete`}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}

function useApiKeyColumns({
  onEdit,
  onDelete,
}: {
  onEdit: (apiKey: ApiKey) => void;
  onDelete: (apiKey: ApiKey) => void;
}): TreeTableColumnDef<ApiKey>[] {
  return useMemo(
    () => [
      {
        id: "name",
        header: t`Key name`,
        minWidth: 140,
        enableSorting: true,
        accessorFn: (apiKey) => apiKey.name,
        cell: ({ row }) => (
          <Group gap="sm" wrap="nowrap" miw={0}>
            <Ellipsified>{row.original.name}</Ellipsified>
            {row.original.paused_at && (
              <PausedBadge
                pausedAt={row.original.paused_at}
                pausedBy={row.original.paused_by}
              />
            )}
          </Group>
        ),
      },
      {
        id: "group_name",
        header: t`Group`,
        minWidth: 130,
        enableSorting: true,
        accessorFn: (apiKey) => apiKey.group.name,
        cell: ({ row }) => <Ellipsified>{row.original.group.name}</Ellipsified>,
      },
      {
        id: "masked_key",
        header: t`Key`,
        minWidth: 130,
        enableSorting: false,
        accessorFn: (apiKey) => apiKey.masked_key,
        cell: ({ row }) => (
          <Text ff="var(--mb-default-monospace-font-family)">
            {formatMaskedKey(row.original.masked_key)}
          </Text>
        ),
      },
      {
        id: "updated_by_name",
        header: t`Last modified by`,
        minWidth: 130,
        enableSorting: true,
        accessorFn: (apiKey) => apiKey.updated_by?.common_name ?? "",
        cell: ({ row }) => (
          <Ellipsified>
            {row.original.updated_by?.common_name ?? ""}
          </Ellipsified>
        ),
      },
      {
        id: "updated_at",
        header: t`Last modified on`,
        width: 200,
        enableSorting: true,
        sortDescFirst: true,
        accessorFn: (apiKey) => apiKey.updated_at,
        cell: ({ row }) =>
          formatDateTimeWithUnit(row.original.updated_at, "minute"),
      },
      {
        id: "actions",
        header: "",
        width: 64,
        enableSorting: false,
        cell: ({ row }) => (
          <ApiKeyActionsMenu
            apiKey={row.original}
            onEdit={onEdit}
            onDelete={onDelete}
          />
        ),
      },
    ],
    [onEdit, onDelete],
  );
}

function ApiKeysTable({
  apiKeys,
  onEdit,
  onDelete,
}: {
  apiKeys: ApiKey[];
  onEdit: (apiKey: ApiKey) => void;
  onDelete: (apiKey: ApiKey) => void;
}) {
  const columns = useApiKeyColumns({ onEdit, onDelete });
  const instance = useTreeTableInstance<ApiKey>({
    data: apiKeys,
    columns,
    getNodeId,
    defaultRowHeight: 48,
  });

  const getRowProps = useCallback(
    (row: Row<ApiKey>) => ({
      "data-testid": `api-key-row-${row.original.id}`,
      "aria-label": row.original.name,
    }),
    [],
  );

  const handleRowClick = useCallback(
    (row: Row<ApiKey>) => onEdit(row.original),
    [onEdit],
  );

  return (
    <Box data-testid="api-keys-table">
      <TreeTable
        instance={instance}
        hierarchical={false}
        headerVariant="pill"
        ariaLabel={t`API keys`}
        getRowProps={getRowProps}
        onRowClick={handleRowClick}
        classNames={{ cell: S.cell, row: S.row }}
      />
    </Box>
  );
}

export const ManageApiKeys = () => {
  const [modal, setModal] = useState<Modal>(null);
  const [activeApiKey, setActiveApiKey] = useState<null | ApiKey>(null);

  const { data: apiKeys, error, isLoading } = useListApiKeysQuery();

  const sortedApiKeys = useMemo(() => {
    if (!apiKeys) {
      return [];
    }
    return [...apiKeys].sort((a, b) => a.name.localeCompare(b.name));
  }, [apiKeys]);

  const handleClose = () => setModal(null);
  const handleEdit = useCallback((apiKey: ApiKey) => {
    setActiveApiKey(apiKey);
    setModal("edit");
  }, []);
  const handleDelete = useCallback((apiKey: ApiKey) => {
    setActiveApiKey(apiKey);
    setModal("delete");
  }, []);

  const hasKeys = sortedApiKeys.length > 0;
  const activeKeyCount = sortedApiKeys.filter(
    (apiKey) => !apiKey.paused_at,
  ).length;
  const showLoadingOrError = isLoading || Boolean(error);

  return (
    <SettingsPageWrapper>
      <ApiKeyModals
        onClose={handleClose}
        modal={modal}
        activeApiKey={activeApiKey}
        activeKeyCount={activeKeyCount}
      />
      <Group
        justify="space-between"
        align="flex-start"
        gap="xxl"
        data-testid="api-keys-settings-header"
      >
        <Box>
          <Title order={1}>{t`API keys`}</Title>
          <Text c="text-secondary" maw="40rem">
            {t`Create API keys to let users authenticate API calls or make them programmatically.`}
          </Text>
        </Box>
        <Group gap="sm">
          <Button
            variant="subtle"
            component={ForwardRefLink}
            to={Urls.monitorApiKeyUsage()}
            leftSection={<Icon name="key" />}
          >
            {t`View API key usage`}
          </Button>
          <Button
            disabled={activeKeyCount === 0}
            onClick={() => setModal("pause-all")}
          >
            {t`Pause all`}
          </Button>
          <Button variant="filled" onClick={() => setModal("create")}>
            {t`Create an API key`}
          </Button>
        </Group>
      </Group>
      <Card withBorder radius="sm" p={0} style={{ overflow: "hidden" }}>
        {showLoadingOrError ? (
          <Box p="xxl" mih="20rem">
            <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />
          </Box>
        ) : hasKeys ? (
          <ApiKeysTable
            apiKeys={sortedApiKeys}
            onEdit={handleEdit}
            onDelete={handleDelete}
          />
        ) : (
          <Center mih="20rem" data-testid="empty-table-warning">
            <EmptyState
              illustrationElement={
                <Box c="text-primary" lh={0}>
                  <ApiKeysEmptyIllustration aria-hidden />
                </Box>
              }
              message={t`No API keys yet`}
              spacing="sm"
            />
          </Center>
        )}
      </Card>
    </SettingsPageWrapper>
  );
};

function ApiKeyModals({
  onClose,
  modal,
  activeApiKey,
  activeKeyCount,
}: {
  onClose: () => void;
  modal: Modal;
  activeApiKey: ApiKey | null;
  activeKeyCount: number;
}) {
  if (modal === "create") {
    return <CreateApiKeyModal onClose={onClose} />;
  }

  if (modal === "edit" && activeApiKey) {
    return <EditApiKeyModal onClose={onClose} apiKey={activeApiKey} />;
  }

  if (modal === "delete" && activeApiKey) {
    return <DeleteApiKeyModal apiKey={activeApiKey} onClose={onClose} />;
  }

  if (modal === "pause-all") {
    return (
      <PauseAllApiKeysModal activeKeyCount={activeKeyCount} onClose={onClose} />
    );
  }

  return null;
}
