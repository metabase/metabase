import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { Ellipsified, Text, type TreeTableColumnDef } from "metabase/ui";
import {
  useDeleteHttpRequestEnvMutation,
  useListHttpRequestEnvsQuery,
} from "metabase-enterprise/api";
import type { HttpRequestEnv, StoredHttpRequestEnv } from "metabase-types/api";

import { getStatusColumn } from "../../components/HttpListTable";
import { HttpRequestEnvModal } from "../../components/HttpRequestEnvModal";
import {
  HttpRequestValueList,
  type HttpRequestValueRow,
  HttpRequestValueStatusBadge,
  getNameColumn,
  getUsedByColumn,
} from "../../components/HttpRequestValueTable";
import { getUrlWithoutScheme } from "../../utils";

export function HttpRequestEnvListPage() {
  const { data, isLoading, error } = useListHttpRequestEnvsQuery();
  const [deleteEnv] = useDeleteHttpRequestEnvMutation();
  const columns = useMemo(
    () => getColumns(getEnvDefaultLabels(data ?? [])),
    [data],
  );

  return (
    <HttpRequestValueList
      kind="env"
      items={data}
      isLoading={isLoading}
      error={error}
      columns={columns}
      Modal={HttpRequestEnvModal}
      onDelete={(env) => deleteEnv(env.id).unwrap()}
    />
  );
}

/**
 * The defaults that apply to each variable while it isn't set, as a label by name: only for one that every action using
 * it has a default for, such as its template's API root, since an action without one fails instead.
 */
function getEnvDefaultLabels(envs: HttpRequestEnv[]): Map<string, string> {
  return new Map(
    envs.flatMap((env): [string, string][] => {
      const defaults = env.used_by.flatMap((usage) =>
        usage.default !== undefined ? [usage.default] : [],
      );
      const hasDefaultForEveryAction =
        defaults.length > 0 && defaults.length === env.used_by.length;
      const label = _.uniq(defaults).map(getUrlWithoutScheme).join(", ");
      return hasDefaultForEveryAction ? [[env.name, label]] : [];
    }),
  );
}

function getColumns(
  defaultLabels: Map<string, string>,
): TreeTableColumnDef<HttpRequestValueRow<StoredHttpRequestEnv>>[] {
  return [
    getNameColumn("env"),
    {
      id: "value",
      accessorFn: (row) => row.stored?.value ?? "",
      header: t`Value`,
      minWidth: 200,
      cell: ({ row: { original } }) => {
        const defaultLabel = defaultLabels.get(original.name);
        if (original.stored !== undefined) {
          return <Ellipsified>{original.stored.value}</Ellipsified>;
        }
        return defaultLabel === undefined ? null : (
          <Text c="text-secondary">{t`Default: ${defaultLabel}`}</Text>
        );
      },
    },
    getStatusColumn(
      ({ name, stored }) => (
        <HttpRequestValueStatusBadge
          isSet={stored !== undefined}
          defaultLabel={defaultLabels.has(name) ? t`Default in use` : undefined}
        />
      ),
      100,
    ),
    getUsedByColumn(),
  ];
}
