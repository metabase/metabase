import cx from "classnames";
import { t } from "ttag";

import { Flex, type FlexProps, HoverCard, Icon, Text, rem } from "metabase/ui";

import S from "./ViewOnlyBadge.module.css";

type ViewOnlyBadgeProps = FlexProps & {
  message?: string;
};

export function ViewOnlyBadge({
  message,
  className,
  ...props
}: ViewOnlyBadgeProps) {
  return (
    <HoverCard position="bottom-start" disabled={message === undefined}>
      <HoverCard.Target>
        <Flex
          className={cx(S.badge, className)}
          align="center"
          gap="xxs"
          px="xxs"
          py="xxxs"
          {...props}
        >
          <Icon name="lock_filled" size={12} />
          <Text size="xs" fw="bold">
            {t`View-only`}
          </Text>
        </Flex>
      </HoverCard.Target>
      <HoverCard.Dropdown>
        <Text maw={rem(360)} p="lg">
          {message}
        </Text>
      </HoverCard.Dropdown>
    </HoverCard>
  );
}
