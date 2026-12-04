import { useMemo, useState } from "react";
import { t } from "ttag";

import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import {
  Badge,
  Button,
  Card,
  Ellipsified,
  Flex,
  Icon,
  Stack,
  Text,
  TextInput,
  type TreeTableColumnDef,
} from "metabase/ui";
import {
  useDeleteHttpRequestEnvMutation,
  useListHttpRequestEnvsQuery,
} from "metabase-enterprise/api";
import type { StoredHttpRequestEnv } from "metabase-types/api";

import { HttpActionsTabs } from "../../components/HttpActionsTabs";
import { HttpListTable } from "../../components/HttpListTable";
import { HttpRequestDeleteModal } from "../../components/HttpRequestDeleteModal";
import { HttpRequestEnvModal } from "../../components/HttpRequestEnvModal";
import {
  type HttpRequestValueModal,
  type HttpRequestValueRow,
  getActionsColumn,
  getHttpRequestValueRows,
  getNameColumn,
  getUsedByColumn,
} from "../../components/HttpRequestValueTable";
import { getUrlWithoutScheme } from "../../utils";

import { getEnvDefaults } from "./utils";

type EnvRow = HttpRequestValueRow<StoredHttpRequestEnv>;
type EnvModal = HttpRequestValueModal<StoredHttpRequestEnv>;

// Variables are set per instance and never synced, so a read-only remote sync leaves them editable: an action imported
// from git waits for this instance's values.
export function HttpRequestEnvListPage() {
  usePageTitle(t`Variables`);
  const [searchQuery, setSearchQuery] = useState("");
  const [modal, setModal] = useState<EnvModal>();
  const { data: envs, isLoading, error } = useListHttpRequestEnvsQuery();
  const [deleteEnv] = useDeleteHttpRequestEnvMutation();
  const rows = useMemo(
    () => getHttpRequestValueRows<StoredHttpRequestEnv>(envs ?? []),
    [envs],
  );
  const columns = useMemo(
    () => getColumns(getEnvDefaults(envs ?? []), setModal),
    [envs],
  );
  const closeModal = () => setModal(undefined);

  return (
    <PageContainer data-testid="http-action-variables-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`HTTP actions`}</DataStudioBreadcrumbs>
        }
        tabs={<HttpActionsTabs />}
        mb="lg"
      />
      <Stack>
        <Flex gap="sm">
          <TextInput
            placeholder={t`Search...`}
            leftSection={<Icon name="search" />}
            bdrs="sm"
            flex="1"
            value={searchQuery}
            onChange={(event) => setSearchQuery(event.target.value)}
          />
          <Button
            leftSection={<Icon name="add" />}
            onClick={() => setModal({ type: "create", name: "" })}
          >
            {t`New variable`}
          </Button>
        </Flex>
        <Card withBorder p={0}>
          <HttpListTable
            rows={rows}
            columns={columns}
            isLoading={isLoading}
            error={error}
            searchQuery={searchQuery}
            emptyMessage={t`No variables yet`}
            notFoundMessage={t`No variables found`}
            onSearchQueryChange={setSearchQuery}
          />
        </Card>
      </Stack>
      {modal?.type === "create" && (
        <HttpRequestEnvModal initialName={modal.name} onClose={closeModal} />
      )}
      {modal?.type === "edit" && (
        <HttpRequestEnvModal env={modal.stored} onClose={closeModal} />
      )}
      {modal?.type === "delete" && (
        <HttpRequestDeleteModal
          name={modal.stored.name}
          usedBy={modal.stored.used_by}
          onDelete={() => deleteEnv(modal.stored.id).unwrap()}
          onClose={closeModal}
        />
      )}
    </PageContainer>
  );
}

function getColumns(
  envDefaults: Map<string, string[]>,
  onOpenModal: (modal: EnvModal) => void,
): TreeTableColumnDef<EnvRow>[] {
  return [
    getNameColumn("env"),
    {
      id: "value",
      accessorFn: (row) => row.stored?.value ?? "",
      header: t`Value`,
      minWidth: 200,
      cell: ({ row }) => (
        <EnvValue
          row={row.original}
          defaults={envDefaults.get(row.original.name)}
        />
      ),
    },
    {
      id: "status",
      header: t`Status`,
      minWidth: 100,
      cell: ({ row }) => (
        <EnvStatus
          isSet={row.original.stored !== undefined}
          hasDefault={envDefaults.has(row.original.name)}
        />
      ),
    },
    getUsedByColumn(),
    getActionsColumn({ onOpenModal }),
  ];
}

type EnvStatusProps = {
  isSet: boolean;
  hasDefault: boolean;
};

function EnvStatus({ isSet, hasDefault }: EnvStatusProps) {
  if (isSet) {
    return (
      <Badge variant="light" color="positive">
        {t`Set`}
      </Badge>
    );
  }
  if (hasDefault) {
    return (
      <Badge variant="light" color="neutral">
        {t`Default in use`}
      </Badge>
    );
  }
  return (
    <Badge variant="light" color="warning">
      {t`Not set`}
    </Badge>
  );
}

type EnvValueProps = {
  row: EnvRow;
  /** The defaults that apply while the variable isn't set. */
  defaults: string[] | undefined;
};

function EnvValue({ row, defaults }: EnvValueProps) {
  if (row.stored !== undefined) {
    return <Ellipsified>{row.stored.value}</Ellipsified>;
  }
  if (defaults === undefined) {
    return null;
  }
  const defaultLabels = defaults.map(getUrlWithoutScheme).join(", ");
  return <Text c="text-secondary">{t`Default: ${defaultLabels}`}</Text>;
}
