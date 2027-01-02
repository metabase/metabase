import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useNavigate } from "metabase/router";
import {
  Card,
  Flex,
  Icon,
  type RenderRowLink,
  Stack,
  TextInput,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import type { CollectionItem, DataApp } from "metabase-types/api";

import { getColumns } from "./utils";

export type DataAppItemUrlOpts = {
  id: number;
  name: string;
};

type DataAppItemListProps = {
  app: DataApp;
  model: "card" | "action";
  emptyMessage: string;
  getItemUrl: (opts: DataAppItemUrlOpts) => string;
};

export function DataAppItemList({
  app,
  model,
  emptyMessage,
  getItemUrl,
}: DataAppItemListProps) {
  const navigate = useNavigate();
  const [searchQuery, setSearchQuery] = useState("");
  const { data, isLoading, error } = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: [model],
  });
  const items = useMemo(() => data?.data ?? [], [data]);

  const handleRowActivate = useCallback(
    (row: { original: CollectionItem }) => {
      navigate(getItemUrl(row.original));
    },
    [navigate, getItemUrl],
  );

  const renderRowLink = useCallback<RenderRowLink<CollectionItem>>(
    (row, props) => <Link to={getItemUrl(row.original)} {...props} />,
    [getItemUrl],
  );

  const columns = useMemo(() => getColumns(), []);

  const treeTableInstance = useTreeTableInstance({
    data: items,
    columns,
    getNodeId: (item) => String(item.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  return (
    <Stack style={{ overflow: "hidden" }}>
      <TextInput
        placeholder={t`Search...`}
        leftSection={<Icon name="search" />}
        bdrs="sm"
        value={searchQuery}
        onChange={(event) => setSearchQuery(event.target.value)}
      />
      <Flex direction="column" flex={1} mih={0}>
        <Card withBorder p={0}>
          {isLoading ? (
            <TreeTableSkeleton columnWidths={[1]} />
          ) : (
            <TreeTable
              instance={treeTableInstance}
              emptyState={
                <ListEmptyState
                  label={searchQuery ? t`Nothing found` : emptyMessage}
                />
              }
              renderRowLink={renderRowLink}
            />
          )}
        </Card>
      </Flex>
    </Stack>
  );
}
