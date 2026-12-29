import type { Row } from "@tanstack/react-table";
import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import {
  Card,
  Icon,
  type RenderRowLink,
  Stack,
  TextInput,
  type TreeNodeData,
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "metabase/ui";

type SearchableTableProps<T extends TreeNodeData> = {
  data: T[];
  columns: TreeTableColumnDef<T>[];
  onRowActivate: (row: Row<T>) => void;
  ariaLabel: string;
  searchLabel?: string;
  noResultsLabel: string;
  emptyState: ReactNode;
  onRowClick?: (row: Row<T>) => void;
  renderRowLink?: RenderRowLink<T>;
};

export function SearchableTable<T extends TreeNodeData>({
  data,
  columns,
  onRowActivate,
  ariaLabel,
  searchLabel,
  noResultsLabel,
  emptyState,
  onRowClick,
  renderRowLink,
}: SearchableTableProps<T>) {
  const [searchQuery, setSearchQuery] = useState("");
  const instance = useTreeTableInstance({
    data,
    columns,
    getNodeId: (item) => String(item.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate,
  });

  return (
    <Stack>
      <TextInput
        aria-label={searchLabel}
        placeholder={t`Search...`}
        leftSection={<Icon name="search" />}
        bdrs="sm"
        value={searchQuery}
        onChange={(event) => setSearchQuery(event.target.value)}
      />
      <Card withBorder p={0}>
        <TreeTable
          instance={instance}
          emptyState={
            searchQuery ? <ListEmptyState label={noResultsLabel} /> : emptyState
          }
          ariaLabel={ariaLabel}
          onRowClick={onRowClick}
          renderRowLink={renderRowLink}
        />
      </Card>
    </Stack>
  );
}
