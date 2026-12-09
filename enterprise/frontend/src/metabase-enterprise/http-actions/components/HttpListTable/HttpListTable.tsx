import type { Row } from "@tanstack/react-table";
import { type ReactNode, useState } from "react";
import { t } from "ttag";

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
  type TreeNodeData,
  TreeTable,
  type TreeTableColumnDef,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";

type HttpListTableProps<TData extends TreeNodeData> = {
  rows: TData[];
  columns: TreeTableColumnDef<TData>[];
  isLoading: boolean;
  /** Shown in place of the table. */
  error?: unknown;
  emptyMessage: string;
  notFoundMessage: string;
  /** The columns' widths while loading, as fractions of the table's; even by default. */
  skeletonColumnWidths?: number[];
  /** Above the search input, such as the remote sync banner or an alert. */
  banner?: ReactNode;
  /** Next to the search input, such as a New button. */
  toolbar?: ReactNode;
  /** The page a row links to and opens when activated by keyboard; none for a row it gives `undefined`. */
  getRowUrl?: (row: TData) => string | undefined;
};

/** A searchable list of HTTP actions, secrets or variables, with its loading, error and empty states. */
export function HttpListTable<TData extends TreeNodeData>({
  rows,
  columns,
  isLoading,
  error,
  emptyMessage,
  notFoundMessage,
  skeletonColumnWidths = columns.map(() => 1 / columns.length),
  banner,
  toolbar,
  getRowUrl,
}: HttpListTableProps<TData>) {
  const navigate = useNavigate();
  const [searchQuery, setSearchQuery] = useState("");
  const onRowActivate =
    getRowUrl === undefined
      ? undefined
      : ({ original }: Row<TData>) => {
          const url = getRowUrl(original);
          if (url !== undefined) {
            navigate(url);
          }
        };
  const renderRowLink: RenderRowLink<TData> | undefined =
    getRowUrl === undefined
      ? undefined
      : (row, props) => {
          const url = getRowUrl(row.original);
          return url === undefined ? (
            props.children
          ) : (
            <Link to={url} {...props} />
          );
        };
  const instance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate,
  });

  return (
    <Stack style={{ overflow: "hidden" }}>
      {banner}
      <Flex gap="sm">
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          flex="1"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        {toolbar}
      </Flex>
      <Card withBorder p={0}>
        {error ? (
          <LoadingAndErrorWrapper loading={false} error={error} />
        ) : isLoading ? (
          <TreeTableSkeleton columnWidths={skeletonColumnWidths} />
        ) : (
          <TreeTable
            instance={instance}
            emptyState={
              <ListEmptyState
                label={searchQuery ? notFoundMessage : emptyMessage}
              />
            }
            renderRowLink={renderRowLink}
          />
        )}
      </Card>
    </Stack>
  );
}

/** The Status column, with the badge `renderStatus` gives each row. */
export function getStatusColumn<TData extends TreeNodeData>(
  renderStatus: (row: TData) => ReactNode,
  minWidth = 120,
): TreeTableColumnDef<TData> {
  return {
    id: "status",
    header: t`Status`,
    minWidth,
    cell: ({ row }) => renderStatus(row.original),
  };
}
