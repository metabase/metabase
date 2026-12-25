import { FixedSizeIcon, Flex, Group, Stack, Text } from "metabase/ui";
import type { HealthCheckItem } from "metabase-types/api";

import { getStatusInfo } from "../utils";

const ROW_LINE_HEIGHT = "1.25rem";

type HealthCheckItemRowProps = {
  item: HealthCheckItem;
};

export const HealthCheckItemRow = ({ item }: HealthCheckItemRowProps) => {
  const { label, icon, iconColor } = getStatusInfo(item.status);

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
    </Group>
  );
};
