import { useMemo } from "react";
import { t } from "ttag";

import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import {
  Badge,
  Ellipsified,
  FixedSizeIcon,
  Group,
  type TreeTableColumnDef,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListHttpServicesQuery } from "metabase-enterprise/api";
import type { HttpService } from "metabase-types/api";

import { HttpListTable, getStatusColumn } from "../../components/HttpListTable";
import { HTTP_SERVICE_ICON_NAME } from "../../utils";

/** The services that HTTP actions call: the built-in ones and the instance's own, each opening its page. */
export function HttpServiceListPage() {
  const { data, isLoading, error } = useListHttpServicesQuery();
  const columns = useMemo(getColumns, []);

  return (
    <PageContainer data-testid="http-service-list-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`Services`}</DataStudioBreadcrumbs>
        }
        mb="lg"
      />
      <HttpListTable
        rows={data ?? []}
        columns={columns}
        isLoading={isLoading}
        error={error}
        emptyMessage={t`No services yet`}
        notFoundMessage={t`No services found`}
        getRowUrl={(service) => Urls.dataStudioService(service.id)}
      />
    </PageContainer>
  );
}

function getColumns(): TreeTableColumnDef<HttpService>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 200,
      cell: ({ row: { original } }) => (
        <Group gap="sm" wrap="nowrap" miw={0}>
          <FixedSizeIcon name={HTTP_SERVICE_ICON_NAME} />
          <Ellipsified>{original.name}</Ellipsified>
        </Group>
      ),
    },
    {
      id: "type",
      accessorFn: (service) => getServiceTypeLabel(service),
      header: t`Type`,
      minWidth: 100,
      cell: ({ row }) => getServiceTypeLabel(row.original),
    },
    getStatusColumn(
      (service) =>
        service.status === "needs-setup" && (
          <Badge variant="light" color="warning">
            {t`Needs setup`}
          </Badge>
        ),
      120,
    ),
    {
      id: "actions",
      accessorKey: "action_count",
      header: t`Actions`,
      minWidth: 80,
      cell: ({ row }) => row.original.action_count,
    },
  ];
}

function getServiceTypeLabel(service: HttpService): string {
  return service.builtin !== null && service.builtin !== undefined
    ? t`Built-in`
    : t`Custom`;
}
