import type { ReactNode } from "react";

import { Link } from "metabase/common/components/Link";
import { Card, Ellipsified, Flex, Icon, Stack, Text } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type { IconName } from "metabase-types/api";

import S from "./EntityListItem.module.css";

type EntityListItemProps = {
  name: string;
  description?: string | null;
  icon: IconName;
  iconColor?: ColorName;
  href: string;
  badge?: ReactNode;
  ariaLabel?: string;
};

export function EntityListItem({
  name,
  description,
  icon,
  iconColor = "core-brand",
  href,
  badge,
  ariaLabel,
}: EntityListItemProps) {
  return (
    <Card
      className={S.card}
      component={Link}
      to={href}
      aria-label={ariaLabel ?? name}
      role="listitem"
      px="lg"
      py="0.75rem"
      withBorder
    >
      <Stack gap="xxs">
        <Flex align="center" gap="sm">
          <Icon name={icon} c={iconColor} />
          <Ellipsified lines={1} tooltip={name}>
            <Text fw="bold">{name}</Text>
          </Ellipsified>
          {badge}
        </Flex>

        {description && (
          <Text data-testid="list-item-description">{description}</Text>
        )}
      </Stack>
    </Card>
  );
}
