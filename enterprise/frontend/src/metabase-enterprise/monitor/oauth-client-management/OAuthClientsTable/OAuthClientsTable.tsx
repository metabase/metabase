import type { RowSelectionState, SortingState } from "@tanstack/react-table";
import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { MonitorEntityTable } from "metabase/monitor/components/MonitorEntityTable";
import type { OAuthClient } from "metabase-types/api";

import type { OAuthClientRow } from "./types";
import { getColumnWidths, getColumns } from "./utils";

type OAuthClientsTableProps = {
  clients: OAuthClient[] | undefined;
  error: unknown;
  isFetching: boolean;
  isRevokedTab: boolean;
  page: number;
  sorting: SortingState;
  emptyLabel: string;
  onSortingChange: (sorting: SortingState) => void;
};

const toRow = (client: OAuthClient): OAuthClientRow => ({
  ...client,
  id: client.client_id,
});

const NO_ROW_SELECTION: RowSelectionState = {};

const canSelectClient = () => false;

const getRowTestId = (row: OAuthClientRow) => `oauth-client-row-${row.id}`;

export const OAuthClientsTable = ({
  clients,
  isRevokedTab,
  ...tableProps
}: OAuthClientsTableProps) => {
  const columns = useMemo(() => getColumns(isRevokedTab), [isRevokedTab]);
  const rows = useMemo(() => clients?.map(toRow), [clients]);

  return (
    <MonitorEntityTable
      {...tableProps}
      rows={rows}
      columns={columns}
      skeletonColumnWidths={getColumnWidths(isRevokedTab)}
      showCheckboxes={false}
      canSelectRow={canSelectClient}
      rowSelection={NO_ROW_SELECTION}
      selectedRowId={undefined}
      ariaLabel={t`OAuth clients`}
      getRowTestId={getRowTestId}
      onRowSelectionChange={_.noop}
      onRowClick={_.noop}
      data-testid="oauth-clients-table"
    />
  );
};
