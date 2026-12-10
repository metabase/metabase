import { t } from "ttag";

import { MonitorDateCell } from "metabase/monitor/components/MonitorDateCell";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Ellipsified,
  SortableHeaderPill,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";

import { getOAuthClientName, getRevokerName } from "../utils";

import type { OAuthClientRow } from "./types";

const ACTIVE_COLUMN_WIDTHS = [0.24, 0.16, 0.2, 0.08, 0.08, 0.12, 0.12];
const REVOKED_COLUMN_WIDTHS = [0.24, 0.16, 0.18, 0.14, 0.14, 0.14];

const getClientColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "client_name",
  header: t`Client`,
  minWidth: 220,
  enableSorting: true,
  sortDescFirst: false,
  accessorFn: (client) => getOAuthClientName(client),
  cell: ({ row }) => {
    const name = getOAuthClientName(row.original);
    return (
      <Stack gap={0} miw={0}>
        <Ellipsified tooltip={name} alwaysShowTooltip>
          {name}
        </Ellipsified>
        {/* `fz`, not `size`: Ellipsified forwards text props over its own `fz="inherit"` */}
        <Ellipsified
          tooltip={row.original.client_id}
          fz="sm"
          c="text-secondary"
          lh="1rem"
        >
          {row.original.client_id}
        </Ellipsified>
      </Stack>
    );
  },
});

const getScopesColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "scopes",
  header: t`Requested scope`,
  minWidth: 140,
  enableSorting: false,
  accessorFn: (client) => client.scopes.join(", "),
  cell: ({ row }) => {
    const scopes = row.original.scopes.join(", ");
    return (
      <Ellipsified tooltip={scopes}>
        {scopes || EMPTY_CELL_PLACEHOLDER}
      </Ellipsified>
    );
  },
});

const getRedirectUrisColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "redirect_uris",
  header: t`Redirect URIs`,
  minWidth: 180,
  enableSorting: false,
  accessorFn: (client) => client.redirect_uris.join(", "),
  cell: ({ row }) => {
    const uris = row.original.redirect_uris.join(", ");
    return (
      <Ellipsified tooltip={uris}>{uris || EMPTY_CELL_PLACEHOLDER}</Ellipsified>
    );
  },
});

const getUsersColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "user_count",
  header: ({ column }) => (
    <Tooltip
      label={t`Users who can still connect with this client: they hold an access token or a refresh token that is neither revoked nor expired.`}
    >
      <SortableHeaderPill
        name={t`Users`}
        sort={column.getIsSorted() || undefined}
      />
    </Tooltip>
  ),
  width: 100,
  enableSorting: true,
  sortDescFirst: true,
  accessorFn: (client) => client.user_count,
  cell: ({ row }) => row.original.user_count,
});

const getLiveAccessTokensColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "live_access_tokens",
  header: ({ column }) => (
    <Tooltip
      label={t`Access tokens that are neither revoked nor expired. Refresh tokens are not counted.`}
    >
      <SortableHeaderPill
        name={t`Live access tokens`}
        sort={column.getIsSorted() || undefined}
      />
    </Tooltip>
  ),
  width: 170,
  enableSorting: true,
  sortDescFirst: true,
  accessorFn: (client) => client.live_access_tokens,
  cell: ({ row }) => row.original.live_access_tokens,
});

const getLastUsedColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "last_used_at",
  header: t`Last used`,
  width: 170,
  enableSorting: true,
  sortDescFirst: true,
  accessorFn: (client) => client.last_used_at ?? "",
  cell: ({ row }) =>
    row.original.last_used_at ? (
      <MonitorDateCell value={row.original.last_used_at} />
    ) : (
      <Text size="sm" c="text-secondary" lh="1rem">
        {t`Never used`}
      </Text>
    ),
});

const getRegisteredColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "created_at",
  header: t`Registered`,
  width: 170,
  enableSorting: true,
  sortDescFirst: true,
  accessorFn: (client) => client.created_at,
  cell: ({ row }) => <MonitorDateCell value={row.original.created_at} />,
});

const getRevokedColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "revoked_at",
  header: t`Revoked`,
  width: 170,
  enableSorting: true,
  sortDescFirst: true,
  accessorFn: (client) => client.revoked_at ?? "",
  cell: ({ row }) =>
    row.original.revoked_at ? (
      <MonitorDateCell value={row.original.revoked_at} />
    ) : (
      EMPTY_CELL_PLACEHOLDER
    ),
});

const getRevokedByColumn = (): TreeTableColumnDef<OAuthClientRow> => ({
  id: "revoked_by",
  header: t`Revoked by`,
  minWidth: 160,
  enableSorting: false,
  accessorFn: (client) => getRevokerName(client) ?? "",
  cell: ({ row }) => (
    <Ellipsified tooltip={row.original.revoked_by?.email}>
      {getRevokerName(row.original) ?? EMPTY_CELL_PLACEHOLDER}
    </Ellipsified>
  ),
});

export const getColumns = (
  isRevokedTab: boolean,
): TreeTableColumnDef<OAuthClientRow>[] =>
  isRevokedTab
    ? [
        getClientColumn(),
        getScopesColumn(),
        getRedirectUrisColumn(),
        getRegisteredColumn(),
        getRevokedColumn(),
        getRevokedByColumn(),
      ]
    : [
        getClientColumn(),
        getScopesColumn(),
        getRedirectUrisColumn(),
        getUsersColumn(),
        getLiveAccessTokensColumn(),
        getLastUsedColumn(),
        getRegisteredColumn(),
      ];

export const getColumnWidths = (isRevokedTab: boolean): number[] =>
  isRevokedTab ? REVOKED_COLUMN_WIDTHS : ACTIVE_COLUMN_WIDTHS;
