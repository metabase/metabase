import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Button, Icon, Stack, type TreeTableColumnDef } from "metabase/ui";

import { ChangeConfirmModal } from "../ChangeConfirmModal";
import { HttpActionsSectionHeader } from "../HttpActionsSectionHeader";
import { HttpListTable } from "../HttpListTable";

import { type HttpRequestValueModalState, getActionsColumn } from "./columns";
import {
  type HttpRequestValueKind,
  type HttpRequestValueRow,
  type StoredHttpRequestValue,
  type UnsetHttpRequestValue,
  getHttpRequestValueCopy,
  getHttpRequestValueRows,
} from "./utils";

const PAGE_TEST_IDS: Record<HttpRequestValueKind, string> = {
  secret: "http-action-secrets-page",
  env: "http-action-variables-page",
};

type HttpRequestValueListProps<Stored extends StoredHttpRequestValue> = {
  kind: HttpRequestValueKind;
  items: (Stored | UnsetHttpRequestValue)[] | undefined;
  isLoading: boolean;
  error: unknown;
  /** Every column but the row actions, which follow them. */
  columns: TreeTableColumnDef<HttpRequestValueRow<Stored>>[];
  /** The modal that edits `stored`, or creates a value named `name` without it. */
  renderModal: (modal: {
    stored?: Stored;
    name?: string;
    onClose: () => void;
  }) => ReactNode;
  onDelete: (stored: Stored) => Promise<unknown>;
  /** Under the list. */
  children?: ReactNode;
};

/**
 * The list page of the secrets or the variables: the stored ones and the names that actions use without them, which it
 * creates, edits and deletes. They're set per instance and never synced, so they stay editable under a read-only remote
 * sync: an action imported from git waits for this instance's values.
 */
export function HttpRequestValueList<Stored extends StoredHttpRequestValue>({
  kind,
  items,
  isLoading,
  error,
  columns,
  renderModal,
  onDelete,
  children,
}: HttpRequestValueListProps<Stored>) {
  const copy = getHttpRequestValueCopy(kind);
  usePageTitle(copy.pageTitle);
  const [modal, setModal] = useState<HttpRequestValueModalState<Stored>>();
  const rows = useMemo(() => getHttpRequestValueRows(items ?? []), [items]);
  const allColumns = useMemo(
    () => [...columns, getActionsColumn(setModal)],
    [columns],
  );
  const closeModal = () => setModal(undefined);

  return (
    <PageContainer data-testid={PAGE_TEST_IDS[kind]} gap={0}>
      <HttpActionsSectionHeader />
      <Stack gap="2.5rem">
        <HttpListTable
          rows={rows}
          columns={allColumns}
          isLoading={isLoading}
          error={error}
          emptyMessage={copy.emptyMessage}
          notFoundMessage={copy.notFoundMessage}
          toolbar={
            <Button
              leftSection={<Icon name="add" />}
              onClick={() => setModal({ type: "create", name: "" })}
            >
              {copy.newLabel}
            </Button>
          }
        />
        {children}
      </Stack>
      {modal?.type === "create" &&
        renderModal({ name: modal.name, onClose: closeModal })}
      {modal?.type === "edit" &&
        renderModal({ stored: modal.stored, onClose: closeModal })}
      {modal?.type === "delete" && (
        <ChangeConfirmModal
          title={t`Delete ${modal.stored.name}?`}
          affected={{
            label: t`These actions use it and will see it as not set:`,
            items: modal.stored.used_by,
          }}
          message={
            modal.stored.used_by.length > 0
              ? t`This can't be undone.`
              : t`No action uses it. This can't be undone.`
          }
          confirmButtonText={t`Delete`}
          successMessage={t`${modal.stored.name} deleted`}
          onConfirm={() => onDelete(modal.stored)}
          onClose={closeModal}
        />
      )}
    </PageContainer>
  );
}
