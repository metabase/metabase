import { useMemo } from "react";
import { t } from "ttag";

import { Ellipsified, type TreeTableColumnDef } from "metabase/ui";
import {
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestSecretsQuery,
} from "metabase-enterprise/api";
import type { StoredHttpRequestSecret } from "metabase-types/api";

import { getStatusColumn } from "../../components/HttpListTable";
import { HttpRequestSecretModal } from "../../components/HttpRequestSecretModal";
import {
  HttpRequestValueList,
  type HttpRequestValueRow,
  HttpRequestValueStatusBadge,
  getNameColumn,
  getUsedByColumn,
} from "../../components/HttpRequestValueTable";

import { HttpRequestIdentityPanel } from "./HttpRequestIdentityPanel";

export function HttpRequestSecretListPage() {
  const { data, isLoading, error } = useListHttpRequestSecretsQuery();
  const [deleteSecret] = useDeleteHttpRequestSecretMutation();
  const columns = useMemo(getColumns, []);

  return (
    <HttpRequestValueList
      kind="secret"
      items={data}
      isLoading={isLoading}
      error={error}
      columns={columns}
      Modal={HttpRequestSecretModal}
      onDelete={(secret) => deleteSecret(secret.id).unwrap()}
    >
      <HttpRequestIdentityPanel />
    </HttpRequestValueList>
  );
}

function getColumns(): TreeTableColumnDef<
  HttpRequestValueRow<StoredHttpRequestSecret>
>[] {
  return [
    getNameColumn("secret"),
    {
      id: "allowed-origins",
      accessorFn: (row) => row.stored?.allowed_hosts.join(", ") ?? "",
      header: t`Allowed origins`,
      minWidth: 200,
      cell: ({ row }) => (
        <Ellipsified>
          {row.original.stored?.allowed_hosts.join(", ")}
        </Ellipsified>
      ),
    },
    getStatusColumn(
      ({ stored }) => (
        <HttpRequestValueStatusBadge isSet={stored !== undefined} />
      ),
      100,
    ),
    getUsedByColumn(),
    {
      id: "creator",
      accessorFn: (row) => row.stored?.creator?.common_name ?? "",
      header: t`Created by`,
      minWidth: 120,
      cell: ({ row }) => (
        <Ellipsified>{row.original.stored?.creator?.common_name}</Ellipsified>
      ),
    },
  ];
}
