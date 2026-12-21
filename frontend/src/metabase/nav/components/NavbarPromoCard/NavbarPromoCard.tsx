import type { ReactNode } from "react";
import { t } from "ttag";

import { IconButtonWrapper } from "metabase/common/components/IconButtonWrapper";
import { Link } from "metabase/common/components/Link";
import { Anchor, Flex, Icon, Paper, Stack, Text } from "metabase/ui";

import S from "./NavbarPromoCard.module.css";

type InternalNavbarPromoCardLink = {
  linkTo: string;
  linkHref?: never;
};

type ExternalNavbarPromoCardLink = {
  linkHref: string;
  linkTo?: never;
};

type NavbarPromoCardLink =
  | InternalNavbarPromoCardLink
  | ExternalNavbarPromoCardLink;

type NavbarPromoCardProps = {
  icon: ReactNode;
  title: string;
  body?: ReactNode;
  linkText: string;
  external?: boolean;
  onDismiss?: () => void;
} & NavbarPromoCardLink;

export function NavbarPromoCard({
  icon,
  title,
  body,
  linkText,
  linkTo,
  linkHref,
  external,
  onDismiss,
}: NavbarPromoCardProps) {
  return (
    <Paper p="lg" shadow="sm" withBorder>
      <Stack gap="sm">
        <Flex justify="space-between" align="flex-start">
          <span className={S.IconWrapper}>{icon}</span>
          {onDismiss && (
            <IconButtonWrapper
              className={S.DismissIconButtonWrapper}
              aria-label={t`Dismiss notification`}
              onClick={onDismiss}
            >
              <Icon name="close" />
            </IconButtonWrapper>
          )}
        </Flex>

        <Stack gap={4}>
          <Text fw="bold" size="sm">
            {title}
          </Text>
          {body && (
            <Text className={S.Body} size="sm">
              {body}
            </Text>
          )}
        </Stack>

        {linkHref !== undefined ? (
          <Anchor
            component="a"
            href={linkHref}
            size="sm"
            fw="bold"
            target={external ? "_blank" : undefined}
            rel={external ? "noreferrer" : undefined}
          >
            {linkText}
          </Anchor>
        ) : (
          <Anchor component={Link} to={linkTo} size="sm" fw="bold">
            {linkText}
          </Anchor>
        )}
      </Stack>
    </Paper>
  );
}
