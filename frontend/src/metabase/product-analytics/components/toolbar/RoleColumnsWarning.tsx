import type { ReactElement } from "react";
import { c, t } from "ttag";

import { getColumnRoleLabel } from "metabase/product-analytics-core";
import { Button, Group, HoverCard, List, Stack, Text, rem } from "metabase/ui";

import type { RoleColumnChange } from "../../role-column-changes";

type RoleColumnsWarningProps = {
  title: string;
  changes: RoleColumnChange[];
  onUpdate: () => void;
  /** What shows the warning when hovered. */
  children: ReactElement;
};

/**
 * A warning that the event table's role columns have changed since the
 * analysis was saved. It lists the changes and offers to use the table's
 * columns.
 */
export const RoleColumnsWarning = ({
  title,
  changes,
  onUpdate,
  children,
}: RoleColumnsWarningProps) => (
  // Inline, so the dropdown's button comes next in the tab order.
  <HoverCard position="bottom-start" withinPortal={false}>
    <HoverCard.Target>{children}</HoverCard.Target>
    <HoverCard.Dropdown>
      <Stack p="lg" gap="lg" maw={rem(480)}>
        <Stack gap="sm">
          <Stack gap="xs">
            <Text fw="bold">{title}</Text>
            <Text c="text-secondary">
              {t`This analysis still uses the settings it was saved with.`}
            </Text>
          </Stack>
          <List spacing="xs">
            {changes.map((change) => (
              <List.Item key={change.key}>
                <RoleColumnChangeText change={change} />
              </List.Item>
            ))}
          </List>
        </Stack>
        <Group justify="flex-end">
          <Button variant="filled" onClick={onUpdate}>
            {t`Use new settings`}
          </Button>
        </Group>
      </Stack>
    </HoverCard.Dropdown>
  </HoverCard>
);

const RoleColumnChangeText = ({ change }: { change: RoleColumnChange }) => {
  const role = getColumnRoleLabel(change.key);
  const { analysisColumnKey, analysisColumnName, tableColumnName } = change;
  if (analysisColumnKey === null) {
    return c(
      "{0} is a column role, like Session. {1} is the column the event settings give it now. The analysis has none",
    ).t`${role} column set to ${tableColumnName}`;
  }
  return analysisColumnName !== null
    ? c(
        "{0} is a column role, like Person or Event time. {1} is the column an analysis uses for it, {2} is the column the event settings give it now",
      )
        .t`${role} column changed from ${analysisColumnName} to ${tableColumnName}`
    : c(
        "{0} is a column role, like Person or Event time. {1} is the column the event settings give it now",
      ).t`${role} column changed from a deleted column to ${tableColumnName}`;
};
