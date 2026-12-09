import { useMemo } from "react";
import { t } from "ttag";

import { Ellipsified, Text, type TreeTableColumnDef } from "metabase/ui";
import {
  useDeleteHttpRequestEnvMutation,
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestEnvsQuery,
  useListHttpRequestSecretsQuery,
} from "metabase-enterprise/api";
import type {
  HttpService,
  StoredHttpRequestEnv,
  StoredHttpRequestSecret,
} from "metabase-types/api";

import { getStatusColumn } from "../../components/HttpListTable";
import {
  HttpRequestValueList,
  type HttpRequestValueRow,
  HttpRequestValueStatusBadge,
  getNameColumn,
} from "../../components/HttpRequestValueTable";
import { getUrlWithoutScheme } from "../../utils";

type ServiceValueListProps = {
  service: HttpService;
};

/** The secrets of `service`: the stored ones and the names it or its actions use without them. */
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
export function ServiceEnvList({ service }: ServiceValueListProps) {
  const { data, isLoading, error } = useListHttpRequestEnvsQuery(service.id);
  const [deleteEnv] = useDeleteHttpRequestEnvMutation();
  const columns = useMemo(() => getEnvColumns(service), [service]);

  return (
    <HttpRequestValueList
      kind="env"
      serviceId={service.id}
      items={data}
      isLoading={isLoading}
      error={error}
      columns={columns}
      onDelete={(env) =>
        deleteEnv({ serviceId: service.id, id: env.id }).unwrap()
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
      ({ stored }) => (
        <HttpRequestValueStatusBadge isSet={stored !== undefined} />
      ),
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

function getEnvColumns(
  service: HttpService,
): TreeTableColumnDef<HttpRequestValueRow<StoredHttpRequestEnv>>[] {
  const defaults = new Map(
    (service.env ?? []).flatMap(
      ({ name, default: value }): [string, string][] =>
        value !== undefined ? [[name, value]] : [],
    ),
  );
  return [
    getNameColumn("env"),
    {
      id: "value",
      accessorFn: (row) => row.stored?.value ?? "",
      header: t`Value`,
      minWidth: 200,
      cell: ({ row: { original } }) => {
        const defaultValue = defaults.get(original.name);
        if (original.stored !== undefined) {
          return <Ellipsified>{original.stored.value}</Ellipsified>;
        }
        return defaultValue === undefined ? null : (
          <Text c="text-secondary">
            {t`Default: ${getUrlWithoutScheme(defaultValue)}`}
          </Text>
        );
      },
    },
    getStatusColumn(
      ({ name, stored }) => (
        <HttpRequestValueStatusBadge
          isSet={stored !== undefined}
          defaultLabel={defaults.has(name) ? t`Default in use` : undefined}
        />
      ),
      100,
    ),
  ];
}
