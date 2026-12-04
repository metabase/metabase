import type { OnChangeFn, Row } from "@tanstack/react-table";
import { type ReactNode, useCallback, useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useNavigate } from "metabase/router";
import {
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";

import type { HttpActionRow } from "./types";
import { getColumns } from "./utils";

type HttpActionTableProps = {
  rows: HttpActionRow[];
  isLoading: boolean;
  error: unknown;
  searchQuery: string;
  emptyMessage: string;
  renderRowMenu?: (row: HttpActionRow) => ReactNode;
  onSearchQueryChange: OnChangeFn<string>;
};

export function HttpActionTable({
  rows,
  isLoading,
  error,
  searchQuery,
  emptyMessage,
  renderRowMenu,
  onSearchQueryChange,
}: HttpActionTableProps) {
  const navigate = useNavigate();
  const columns = useMemo(() => getColumns({ renderRowMenu }), [renderRowMenu]);

  const handleRowActivate = useCallback(
    (row: Row<HttpActionRow>) => {
      navigate(Urls.dataStudioHttpAction(row.original.id));
    },
    [navigate],
  );

  const treeTableInstance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: onSearchQueryChange,
    onRowActivate: handleRowActivate,
  });

  if (error) {
    return <LoadingAndErrorWrapper loading={false} error={error} />;
  }

  if (isLoading) {
    return (
      <TreeTableSkeleton columnWidths={[0.2, 0.2, 0.25, 0.1, 0.15, 0.05]} />
    );
  }

  return (
    <TreeTable
      instance={treeTableInstance}
      emptyState={
        <ListEmptyState
          label={searchQuery ? t`No HTTP actions found` : emptyMessage}
        />
      }
      onRowClick={handleRowActivate}
    />
  );
}
