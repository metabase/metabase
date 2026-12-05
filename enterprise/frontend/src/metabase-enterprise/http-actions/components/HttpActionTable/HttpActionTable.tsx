import type { OnChangeFn, Row } from "@tanstack/react-table";
import { type ReactNode, useCallback, useMemo } from "react";
import { t } from "ttag";

import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

import { HttpListTable } from "../HttpListTable";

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

  return (
    <HttpListTable
      rows={rows}
      columns={columns}
      isLoading={isLoading}
      error={error}
      searchQuery={searchQuery}
      emptyMessage={emptyMessage}
      notFoundMessage={t`No HTTP actions found`}
      skeletonColumnWidths={[0.2, 0.2, 0.25, 0.1, 0.15, 0.05]}
      onSearchQueryChange={onSearchQueryChange}
      onRowActivate={handleRowActivate}
    />
  );
}
