import { useMemo, useState } from "react";
import { t } from "ttag";

import {
  useDeleteHttpRequestSecretMutation,
  useListHttpRequestSecretsQuery,
} from "metabase/api";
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
  TextInput,
  type TreeTableColumnDef,
} from "metabase/ui";
import type { StoredHttpRequestSecret } from "metabase-types/api";

import { HttpActionsTabs } from "../../components/HttpActionsTabs";
import { HttpRequestDeleteModal } from "../../components/HttpRequestDeleteModal";
import { HttpRequestSecretModal } from "../../components/HttpRequestSecretModal";
import {
  type HttpRequestValueModal,
  type HttpRequestValueRow,
  HttpRequestValueTable,
  getActionsColumn,
  getHttpRequestValueRows,
  getNameColumn,
  getUsedByColumn,
} from "../../components/HttpRequestValueTable";

import { HttpRequestIdentityPanel } from "./HttpRequestIdentityPanel";

type SecretRow = HttpRequestValueRow<StoredHttpRequestSecret>;
type SecretModal = HttpRequestValueModal<StoredHttpRequestSecret>;

// Secrets are set per instance and never synced, so a read-only remote sync leaves them, and the identity setup,
// editable: an action imported from git waits for this instance's values.
export function HttpRequestSecretListPage() {
  usePageTitle(t`Secrets`);
  const [searchQuery, setSearchQuery] = useState("");
  const [modal, setModal] = useState<SecretModal>();
  const { data: secrets, isLoading, error } = useListHttpRequestSecretsQuery();
  const [deleteSecret] = useDeleteHttpRequestSecretMutation();
  const rows = useMemo(() => getHttpRequestValueRows(secrets ?? []), [secrets]);
  const columns = useMemo(() => getColumns(setModal), []);
  const closeModal = () => setModal(undefined);

  return (
    <PageContainer data-testid="http-action-secrets-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`HTTP actions`}</DataStudioBreadcrumbs>
        }
        tabs={<HttpActionsTabs />}
        mb="lg"
      />
      <Stack gap="2.5rem">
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
              {t`New secret`}
            </Button>
          </Flex>
          <Card withBorder p={0}>
            <HttpRequestValueTable
              rows={rows}
              columns={columns}
              isLoading={isLoading}
              error={error}
              searchQuery={searchQuery}
              emptyMessage={t`No secrets yet`}
              notFoundMessage={t`No secrets found`}
              onSearchQueryChange={setSearchQuery}
            />
          </Card>
        </Stack>
        <HttpRequestIdentityPanel />
      </Stack>
      {modal?.type === "create" && (
        <HttpRequestSecretModal initialName={modal.name} onClose={closeModal} />
      )}
      {modal?.type === "edit" && (
        <HttpRequestSecretModal secret={modal.stored} onClose={closeModal} />
      )}
      {modal?.type === "delete" && (
        <HttpRequestDeleteModal
          name={modal.stored.name}
          usedBy={modal.stored.used_by}
          onDelete={() => deleteSecret(modal.stored.id).unwrap()}
          onClose={closeModal}
        />
      )}
    </PageContainer>
  );
}

function getColumns(
  onOpenModal: (modal: SecretModal) => void,
): TreeTableColumnDef<SecretRow>[] {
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
    {
      id: "status",
      header: t`Status`,
      minWidth: 100,
      cell: ({ row }) => {
        const isSet = row.original.stored !== undefined;
        return (
          <Badge variant="light" color={isSet ? "positive" : "warning"}>
            {isSet ? t`Set` : t`Not set`}
          </Badge>
        );
      },
    },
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
    getActionsColumn({ onOpenModal }),
  ];
}
