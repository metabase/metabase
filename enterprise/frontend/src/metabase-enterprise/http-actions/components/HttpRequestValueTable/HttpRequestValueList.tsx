import { useMemo, useState } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Box, Button, Icon, type TreeTableColumnDef } from "metabase/ui";
import type { HttpServiceId } from "metabase-types/api";

import { HttpListTable } from "../HttpListTable";

import { HttpRequestValueDeleteModal } from "./HttpRequestValueDeleteModal";
import { getActionsColumn, getRowUrl } from "./columns";
import {
  type HttpRequestValueKind,
  type HttpRequestValueRow,
  type StoredHttpRequestValue,
  type UnstoredHttpRequestValue,
  getHttpRequestValueCopy,
  getHttpRequestValueRows,
  getHttpRequestValueUrls,
} from "./utils";

type HttpRequestValueListProps<Stored extends StoredHttpRequestValue> = {
  kind: HttpRequestValueKind;
  serviceId: HttpServiceId;
  items: (Stored | UnstoredHttpRequestValue)[] | undefined;
  isLoading: boolean;
  error: unknown;
  /** Every column but the row actions, which follow them. */
  columns: TreeTableColumnDef<HttpRequestValueRow<Stored>>[];
  onDelete: (stored: Stored) => Promise<unknown>;
};

/**
 * The secrets or the variables of a service: the stored ones and the names that the service or its actions use without
 * them. A row opens a stored value's page, or the page that sets a name, and its menu deletes a stored value. They're
 * set per instance and never synced, so they stay editable while the service itself is read-only: an action imported
 * from git waits for this instance's values.
 */
export function HttpRequestValueList<Stored extends StoredHttpRequestValue>({
  kind,
  serviceId,
  items,
  isLoading,
  error,
  columns,
  onDelete,
}: HttpRequestValueListProps<Stored>) {
  const copy = getHttpRequestValueCopy(kind);
  const [deleting, setDeleting] = useState<Stored>();
  const rows = useMemo(() => getHttpRequestValueRows(items ?? []), [items]);
  const allColumns = useMemo(
    () => [...columns, getActionsColumn<Stored>(setDeleting)],
    [columns],
  );

  return (
    <Box data-testid={copy.testId}>
      <HttpListTable
        rows={rows}
        columns={allColumns}
        isLoading={isLoading}
        error={error}
        emptyMessage={copy.emptyMessage}
        notFoundMessage={copy.notFoundMessage}
        toolbar={
          <Button
            component={Link}
            to={getHttpRequestValueUrls(kind, serviceId).create()}
            leftSection={<Icon name="add" />}
          >
            {t`New`}
          </Button>
        }
        getRowUrl={(row) => getRowUrl(kind, serviceId, row)}
      />
      {deleting !== undefined && (
        <HttpRequestValueDeleteModal
          stored={deleting}
          onDelete={onDelete}
          onClose={() => setDeleting(undefined)}
        />
      )}
    </Box>
  );
}
