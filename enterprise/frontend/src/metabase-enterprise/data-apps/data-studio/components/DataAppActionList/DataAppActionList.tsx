import { useDisclosure } from "@mantine/hooks";
import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import {
  useListActionProvidersQuery,
  useListCollectionItemsQuery,
  useListHttpActionsQuery,
} from "metabase/api";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useMetadataToasts } from "metabase/common/hooks";
import { ManagedInGitBanner } from "metabase/data-studio/http-actions/components/ManagedInGitBanner";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import {
  Button,
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import {
  useGetDataAppQuery,
  useSetDataAppAllowedActionsMutation,
} from "metabase-enterprise/api";
import type { BaseEntityId, DataApp } from "metabase-types/api";

import { AllowHttpActionModal } from "./AllowHttpActionModal";
import type { DataAppActionRow } from "./types";
import { getColumns, getRowUrl, getRows } from "./utils";

type DataAppActionListProps = {
  app: DataApp;
};

/**
 * The actions the app may run: those in its collection, and the HTTP actions on its allowed list, which can be
 * changed here unless remote sync is read-only.
 */
export function DataAppActionList({ app }: DataAppActionListProps) {
  const navigate = useNavigate();
  const [searchQuery, setSearchQuery] = useState("");
  const [isAllowing, { open: openAllowing, close: closeAllowing }] =
    useDisclosure(false);
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsRemoteSyncReadOnly,
  );

  const collectionActionsQuery = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["action"],
  });
  const httpActionsQuery = useListHttpActionsQuery();
  const providersQuery = useListActionProvidersQuery();
  const [setAllowedActions, { isLoading: isSaving }] =
    useSetDataAppAllowedActionsMutation();
  const { isFetching: isAppFetching } = useGetDataAppQuery(app.slug);
  // A change sends the whole list, so the next one waits until the app is read back with the last one saved.
  const isChangePending = isSaving || isAppFetching;
  const { sendErrorToast } = useMetadataToasts();

  const rows = useMemo(
    () =>
      getRows({
        app,
        collectionActions: collectionActionsQuery.data?.data ?? [],
        httpActions: httpActionsQuery.data ?? [],
        providers: providersQuery.data ?? [],
      }),
    [
      app,
      collectionActionsQuery.data,
      httpActionsQuery.data,
      providersQuery.data,
    ],
  );

  const handleRemove = useCallback(
    async (entityId: BaseEntityId) => {
      const { error } = await setAllowedActions({
        slug: app.slug,
        entity_ids: app.allowed_actions.filter((id) => id !== entityId),
      });
      if (error) {
        sendErrorToast(t`Failed to update the allowed actions`);
      }
    },
    [app.slug, app.allowed_actions, setAllowedActions, sendErrorToast],
  );

  const columns = useMemo(
    () =>
      getColumns({
        onRemove: isRemoteSyncReadOnly ? undefined : handleRemove,
        isChangePending,
      }),
    [isRemoteSyncReadOnly, handleRemove, isChangePending],
  );

  const handleRowActivate = useCallback(
    (row: Row<DataAppActionRow>) => {
      const url = getRowUrl(app, row.original);
      if (url !== undefined) {
        navigate(url);
      }
    },
    [app, navigate],
  );

  const treeTableInstance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => row.id,
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  const isLoading =
    collectionActionsQuery.isLoading ||
    httpActionsQuery.isLoading ||
    providersQuery.isLoading;
  const error =
    collectionActionsQuery.error ??
    httpActionsQuery.error ??
    providersQuery.error;

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <Stack style={{ overflow: "hidden" }}>
      {isRemoteSyncReadOnly && <ManagedInGitBanner />}
      <Flex gap="sm">
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex="1"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {!isRemoteSyncReadOnly && (
          <Button
            leftSection={<Icon name="add" />}
            disabled={isChangePending}
            onClick={openAllowing}
          >
            {t`Allow HTTP action`}
          </Button>
        )}
      </Flex>
      <Flex direction="column" flex={1} mih={0}>
        <Card withBorder p={0}>
          {isLoading ? (
            <TreeTableSkeleton columnWidths={[0.4, 0.3, 0.25, 0.05]} />
          ) : (
            <TreeTable
              instance={treeTableInstance}
              emptyState={
                <ListEmptyState
                  label={searchQuery ? t`Nothing found` : t`No actions yet`}
                />
              }
              onRowClick={handleRowActivate}
            />
          )}
        </Card>
      </Flex>
      {isAllowing && (
        <AllowHttpActionModal
          app={app}
          httpActions={httpActionsQuery.data ?? []}
          onClose={closeAllowing}
        />
      )}
    </Stack>
  );
}
