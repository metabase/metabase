import { useMemo } from "react";
import { t } from "ttag";

import { Ellipsified, Text, type TreeTableColumnDef } from "metabase/ui";
import {
  useDeleteHttpRequestSecretMutation,
  useDeleteHttpRequestVariableMutation,
  useListHttpRequestSecretsQuery,
  useListHttpRequestVariablesQuery,
} from "metabase-enterprise/api";
import type {
  HttpService,
  StoredHttpRequestSecret,
  StoredHttpRequestVariable,
} from "metabase-types/api";

import { getStatusColumn } from "../../components/HttpListTable";
import {
  HttpRequestValueList,
  type HttpRequestValueRow,
  HttpRequestValueStatusBadge,
  getNameColumn,
} from "../../components/HttpRequestValueTable";
import { getUrlWithoutScheme, getVariableDefaults } from "../../utils";

type ServiceValueListProps = {
  service: HttpService;
};

/** The secrets of `service`, set or not. */
export function ServiceSecretList({ service }: ServiceValueListProps) {
  const { data, isLoading, error } = useListHttpRequestSecretsQuery(service.id);
  const [deleteSecret] = useDeleteHttpRequestSecretMutation();
  const columns = useMemo(getSecretColumns, []);

  return (
    <HttpRequestValueList
      kind="secret"
      serviceId={service.id}
      items={data}
      isLoading={isLoading}
      error={error}
      columns={columns}
      onDelete={(secret) =>
        deleteSecret({ serviceId: service.id, id: secret.id }).unwrap()
      }
    />
  );
}

/** The variables of `service`, with the default it lists for each one that isn't set. */
export function ServiceVariableList({ service }: ServiceValueListProps) {
  const { data, isLoading, error } = useListHttpRequestVariablesQuery(
    service.id,
  );
  const [deleteVariable] = useDeleteHttpRequestVariableMutation();
  const columns = useMemo(() => getVariableColumns(service), [service]);

  return (
    <HttpRequestValueList
      kind="variable"
      serviceId={service.id}
      items={data}
      isLoading={isLoading}
      error={error}
      columns={columns}
      onDelete={(variable) =>
        deleteVariable({ serviceId: service.id, id: variable.id }).unwrap()
      }
    />
  );
}

function getSecretColumns(): TreeTableColumnDef<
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
      ({ isSet }) => <HttpRequestValueStatusBadge isSet={isSet} />,
      100,
    ),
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

function getVariableColumns(
  service: HttpService,
): TreeTableColumnDef<HttpRequestValueRow<StoredHttpRequestVariable>>[] {
  const defaults = getVariableDefaults(service);
  return [
    getNameColumn("variable"),
    {
      id: "value",
      accessorFn: (row) => row.stored?.value ?? "",
      header: t`Value`,
      minWidth: 200,
      cell: ({ row: { original } }) => {
        const defaultValue = defaults.get(original.name);
        if (original.isSet) {
          return <Ellipsified>{original.stored?.value}</Ellipsified>;
        }
        return defaultValue === undefined ? null : (
          <Text c="text-secondary">
            {t`Default: ${getUrlWithoutScheme(defaultValue)}`}
          </Text>
        );
      },
    },
    getStatusColumn(
      ({ name, isSet }) => (
        <HttpRequestValueStatusBadge
          isSet={isSet}
          defaultLabel={defaults.has(name) ? t`Default in use` : undefined}
        />
      ),
      100,
    ),
  ];
}
