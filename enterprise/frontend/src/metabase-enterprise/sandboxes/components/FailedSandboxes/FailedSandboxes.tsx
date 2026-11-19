import { useMemo } from "react";
import { msgid, ngettext, t } from "ttag";

import { useListFailedSandboxesQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { getFieldsPermission } from "metabase/permissions";
import type {
  FailedSandboxCellMarkProps,
  FailedSandboxScope,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";
import { Alert, Box, Group, Icon, Stack, Text, Tooltip } from "metabase/ui";
import {
  DataPermission,
  DataPermissionValue,
  type FailedSandbox,
  type GroupsPermissions,
} from "metabase-types/api";

import { getStagedFixKeys } from "../../selectors";
import { getEditSegmentedAccessUrl } from "../../urls";
import { getPolicyKey } from "../../utils";

const NOTICE_LINK_LIMIT = 5;

const getSchemaKey = (schemaName: string | null | undefined) =>
  schemaName ?? "";

const isInScope = (
  sandbox: FailedSandbox,
  { groupId, entityId }: FailedSandboxScope,
) => {
  const isInGroup = groupId == null || sandbox.group_id === groupId;
  const isInDatabase =
    entityId == null || sandbox.database_id === entityId.databaseId;
  const isInSchema =
    entityId?.schemaName === undefined ||
    getSchemaKey(sandbox.schema) === getSchemaKey(entityId.schemaName);
  const isInTable =
    entityId?.tableId == null || sandbox.table_id === entityId.tableId;
  return isInGroup && isInDatabase && isInSchema && isInTable;
};

const isSandboxedIn = (graph: GroupsPermissions, sandbox: FailedSandbox) =>
  getFieldsPermission(
    graph,
    sandbox.group_id,
    {
      databaseId: sandbox.database_id,
      schemaName: getSchemaKey(sandbox.schema),
      tableId: sandbox.table_id,
    },
    DataPermission.VIEW_DATA,
  ) === DataPermissionValue.SANDBOXED;

const getPermissionGraphs = (state: State) => state.admin.permissions;

// Show failed sandboxes as they would be after saving.
function useUnfixedSandboxes(sandboxes: FailedSandbox[] | undefined) {
  const stagedFixKeys = useSelector(getStagedFixKeys);
  const { dataPermissions, originalDataPermissions } =
    useSelector(getPermissionGraphs);
  return useMemo(() => {
    const isUnsandboxingStaged = (sandbox: FailedSandbox) =>
      dataPermissions != null &&
      originalDataPermissions != null &&
      isSandboxedIn(originalDataPermissions, sandbox) &&
      !isSandboxedIn(dataPermissions, sandbox);
    return (sandboxes ?? []).filter(
      (sandbox) =>
        !stagedFixKeys.has(getPolicyKey(sandbox)) &&
        !isUnsandboxingStaged(sandbox),
    );
  }, [sandboxes, stagedFixKeys, dataPermissions, originalDataPermissions]);
}

function useFailedSandboxesInScope(scope: FailedSandboxScope) {
  const { data } = useListFailedSandboxesQuery();
  return useUnfixedSandboxes(data?.data).filter((sandbox) =>
    isInScope(sandbox, scope),
  );
}

const getBrokenQueryCountMessage = (count: number) =>
  ngettext(
    msgid`${count} sandbox has a broken query`,
    `${count} sandboxes have broken queries`,
    count,
  );

const getSandboxModalUrl = (
  sandbox: FailedSandbox,
  view: "database" | "group",
) =>
  getEditSegmentedAccessUrl(
    {
      databaseId: sandbox.database_id,
      schemaName: sandbox.schema ?? undefined,
      tableId: sandbox.table_id,
    },
    sandbox.group_id,
    view,
  );

export function FailedSandboxCellMark({
  groupId,
  entityId,
  permission,
  value,
  view,
}: FailedSandboxCellMarkProps) {
  const sandboxes = useFailedSandboxesInScope({ groupId, entityId });
  const [sandbox] = sandboxes;

  if (permission !== DataPermission.VIEW_DATA || sandbox == null) {
    return null;
  }

  if (entityId.tableId == null) {
    const tableNames = sandboxes.map(({ table_name }) => table_name).join(", ");
    return (
      <Tooltip label={t`Blocked until fixed: ${tableNames}`}>
        <Group gap="xs" wrap="nowrap" data-testid="failed-sandbox-rollup">
          <Icon name="warning" c="feedback-negative" />
          <Text size="sm" c="text-secondary">
            {getBrokenQueryCountMessage(sandboxes.length)}
          </Text>
        </Group>
      </Tooltip>
    );
  }

  if (value !== DataPermissionValue.SANDBOXED) {
    return null;
  }

  return (
    <Tooltip
      label={t`${sandbox.group_name} can’t see ${sandbox.table_name}: this sandbox has a broken query and must be recreated. Click to fix it.`}
    >
      <Link to={getSandboxModalUrl(sandbox, view)}>
        <Group gap="xs" wrap="nowrap">
          <Icon name="warning" c="feedback-negative" />
          <Text size="sm" fw="bold" c="feedback-negative">
            {t`Blocked: needs a query`}
          </Text>
        </Group>
      </Link>
    </Tooltip>
  );
}

export function FailedSandboxSidebarMark(scope: FailedSandboxScope) {
  const count = useFailedSandboxesInScope(scope).length;

  if (count === 0) {
    return null;
  }

  return (
    <Tooltip label={getBrokenQueryCountMessage(count)}>
      <Icon
        name="warning"
        c="feedback-negative"
        mx="sm"
        aria-label={getBrokenQueryCountMessage(count)}
      />
    </Tooltip>
  );
}

export function FailedSandboxesNotice() {
  const { data } = useListFailedSandboxesQuery();
  const unfixed = useUnfixedSandboxes(data?.data);
  const total = unfixed.length;

  if (total === 0) {
    return null;
  }

  const listed = unfixed.slice(0, NOTICE_LINK_LIMIT);
  const unlistedCount = total - listed.length;
  const sandboxCount = ngettext(
    msgid`${total} sandbox`,
    `${total} sandboxes`,
    total,
  );

  return (
    <Box px="xxl" pt="lg">
      <Alert
        color="error"
        icon={<Icon name="warning" />}
        title={getBrokenQueryCountMessage(total)}
        role="alert"
      >
        <Stack gap="xs">
          <Text>
            {t`Sandboxes now hold their own queries, rather than using a card's query. An error occurred during query conversion for ${sandboxCount}.`}
          </Text>
          <Group gap="lg">
            {listed.map((sandbox) => (
              <Link
                key={sandbox.id}
                to={getSandboxModalUrl(sandbox, "database")}
                variant="brand"
              >
                {t`${sandbox.group_name} on ${sandbox.table_name}`}
              </Link>
            ))}
            {unlistedCount > 0 && (
              <Text c="text-secondary">{t`and ${unlistedCount} more`}</Text>
            )}
          </Group>
        </Stack>
      </Alert>
    </Box>
  );
}
