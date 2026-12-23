import { useMemo } from "react";
import { msgid, ngettext, t } from "ttag";

import {
  useGetTableQuery,
  useListGroupTableAccessPoliciesQuery,
  useListPermissionsGroupsQuery,
} from "metabase/api";
import { Link } from "metabase/common/components/Link";
import type { FailedSandboxCellMarkProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Alert, Box, Group, Icon, Stack, Text, Tooltip } from "metabase/ui";
import {
  DataPermission,
  DataPermissionValue,
  type GroupTableAccessPolicy,
} from "metabase-types/api";

import { getIsUnsandboxed, getStagedQueryKeys } from "../../selectors";
import { getEditSegmentedAccessUrl } from "../../urls";
import { getPolicyKey } from "../../utils";

const NOTICE_LINK_LIMIT = 5;

/** The sandboxes that failed the upgrade and that the page's draft neither repairs nor replaces by another access. */
function useFailedSandboxes(): GroupTableAccessPolicy[] {
  const { data } = useListGroupTableAccessPoliciesQuery(undefined);
  const stagedQueryKeys = useSelector(getStagedQueryKeys);
  const isUnsandboxed = useSelector(getIsUnsandboxed);
  return useMemo(
    () =>
      (data ?? []).filter(
        (sandbox) =>
          sandbox.upgrade_failure != null &&
          !stagedQueryKeys.has(getPolicyKey(sandbox)) &&
          !isUnsandboxed(sandbox),
      ),
    [data, stagedQueryKeys, isUnsandboxed],
  );
}

export function FailedSandboxCellMark({
  groupId,
  entityId,
  permission,
  value,
  view,
}: FailedSandboxCellMarkProps) {
  const sandboxes = useFailedSandboxes();
  const isFailed = sandboxes.some(
    (sandbox) =>
      sandbox.group_id === groupId && sandbox.table_id === entityId.tableId,
  );

  if (
    !isFailed ||
    permission !== DataPermission.VIEW_DATA ||
    value !== DataPermissionValue.SANDBOXED
  ) {
    return null;
  }

  return (
    <Tooltip
      label={t`The upgrade couldn’t copy the question this sandbox used. This group can’t query this table until you give the sandbox a query or a column filter. Click to repair it.`}
    >
      <Link to={getEditSegmentedAccessUrl(entityId, groupId, view)}>
        <Group gap="xs" wrap="nowrap">
          <Icon name="warning" c="feedback-negative" />
          <Text size="sm" fw="bold" c="feedback-negative">
            {t`Needs a query`}
          </Text>
        </Group>
      </Link>
    </Tooltip>
  );
}

function FailedSandboxLink({ sandbox }: { sandbox: GroupTableAccessPolicy }) {
  const { data: table } = useGetTableQuery({ id: sandbox.table_id });
  const { data: groups } = useListPermissionsGroupsQuery({});
  const group = groups?.find((group) => group.id === sandbox.group_id);

  if (table == null || group == null) {
    return null;
  }

  const groupName = group.name;
  const tableName = table.display_name;
  return (
    <Link
      to={getEditSegmentedAccessUrl(
        {
          databaseId: table.db_id,
          schemaName: table.schema ?? undefined,
          tableId: sandbox.table_id,
        },
        sandbox.group_id,
        "database",
      )}
      variant="brand"
    >
      {t`${groupName} on ${tableName}`}
    </Link>
  );
}

export function FailedSandboxesNotice() {
  const sandboxes = useFailedSandboxes();
  const total = sandboxes.length;

  if (total === 0) {
    return null;
  }

  const listed = sandboxes.slice(0, NOTICE_LINK_LIMIT);
  const unlistedCount = total - listed.length;

  return (
    <Box px="xxl" pt="lg">
      <Alert
        color="error"
        icon={<Icon name="warning" />}
        title={ngettext(
          msgid`${total} sandbox needs a query`,
          `${total} sandboxes need a query`,
          total,
        )}
        role="alert"
      >
        <Stack gap="xs">
          <Text>
            {ngettext(
              msgid`Sandboxes now keep their own copies of the questions they use. The upgrade couldn’t copy the question of ${total} sandbox. Its group can’t query its table until you give the sandbox a query or a column filter.`,
              `Sandboxes now keep their own copies of the questions they use. The upgrade couldn’t copy the questions of ${total} sandboxes. Their groups can’t query their tables until you give each sandbox a query or a column filter.`,
              total,
            )}
          </Text>
          <Group gap="lg">
            {listed.map((sandbox) => (
              <FailedSandboxLink key={sandbox.id} sandbox={sandbox} />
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
