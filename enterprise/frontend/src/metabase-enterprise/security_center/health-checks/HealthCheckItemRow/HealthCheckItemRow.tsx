import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Button, FixedSizeIcon, Flex, Group, Stack, Text } from "metabase/ui";
import type { HealthCheckId, HealthCheckItem } from "metabase-types/api";

import { getHealthCheckItemAction, getStatusInfo } from "../utils";

const ROW_LINE_HEIGHT = "1.25rem";

type HealthCheckItemRowProps = {
  checkId: HealthCheckId;
  item: HealthCheckItem;
};

export const HealthCheckItemRow = ({
  checkId,
  item,
}: HealthCheckItemRowProps) => {
  const isAdmin = useSelector(getUserIsAdmin);
  const { label, icon, iconColor } = getStatusInfo(item.status);
  const action =
    item.status === "pass" || !isAdmin
      ? null
      : getHealthCheckItemAction(checkId, item);

  return (
    <Group
      gap="sm"
      wrap="nowrap"
      align="stretch"
      px="lg"
      py="sm"
      data-testid="health-check-item"
    >
      <Flex h={ROW_LINE_HEIGHT} align="center">
        <FixedSizeIcon name={icon} c={iconColor} aria-label={label} />
      </Flex>
      <Stack gap="xxs" miw={0} flex={1}>
        {item.entity_name && (
          <Text fw="bold" lh={ROW_LINE_HEIGHT}>
            {item.entity_name}
          </Text>
        )}
        {item.message && (
          <Text c="text-secondary" lh={ROW_LINE_HEIGHT}>
            {item.message}
          </Text>
        )}
      </Stack>
      {action && (
        <Flex align="center">
          <Button component={Link} to={action.url} variant="subtle">
            {action.label}
          </Button>
        </Flex>
      )}
    </Group>
  );
};
