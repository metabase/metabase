import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { Box, Flex, type FlexProps, Icon, UnstyledButton } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import SidebarHeaderS from "./SidebarHeader.module.css";

type HeaderTitleContainerVariant =
  | "default"
  | "back-button"
  | "default-back-button";

type Props = {
  className?: string;
  title?: string;
  icon?: IconName;
  onBack?: () => void;
  onClose?: () => void;
  actions?: ReactNode;
};

function getHeaderVariant({
  hasDefaultBackButton,
  hasOnBackHandler,
}: {
  hasDefaultBackButton: boolean;
  hasOnBackHandler: boolean;
}): HeaderTitleContainerVariant {
  if (hasDefaultBackButton) {
    return "default-back-button";
  }
  if (hasOnBackHandler) {
    return "back-button";
  }
  return "default";
}

export function SidebarHeader({
  className,
  title,
  icon,
  onBack,
  onClose,
  actions,
}: Props) {
  const hasDefaultBackButton = !title && !!onBack;

  const headerVariant = getHeaderVariant({
    hasDefaultBackButton,
    hasOnBackHandler: !!onBack,
  });

  const titleProps = {
    className: cx(SidebarHeaderS.HeaderTitleContainer, {
      [SidebarHeaderS.backButton]: headerVariant === "back-button",
      [SidebarHeaderS.defaultBackButton]:
        headerVariant === "default-back-button",
    }),
    gap: "sm",
    ta: "start",
    "data-testid": "sidebar-header-title",
  } satisfies FlexProps & { "data-testid": string };
  const titleContent = (
    <>
      {onBack && (
        <Icon className={SidebarHeaderS.icon} name="chevronleft" aria-hidden />
      )}
      {icon && <Icon className={SidebarHeaderS.icon} name={icon} aria-hidden />}
      {hasDefaultBackButton ? (
        t`Back`
      ) : (
        <Box
          className={SidebarHeaderS.title}
          component="span"
          pos="relative"
          top={-1}
        >
          {title}
        </Box>
      )}
    </>
  );

  return (
    <Flex
      align="flex-start"
      className={className}
      data-testid="sidebar-header"
      gap="sm"
    >
      {onBack ? (
        <Flex {...titleProps} component={UnstyledButton} onClick={onBack}>
          {titleContent}
        </Flex>
      ) : (
        <Flex {...titleProps}>{titleContent}</Flex>
      )}

      <Flex align="center" gap="sm">
        {actions}
        {onClose && (
          <UnstyledButton
            className={SidebarHeaderS.CloseButton}
            aria-label={t`Close`}
            onClick={onClose}
          >
            <Icon name="close" size={18} aria-hidden />
          </UnstyledButton>
        )}
      </Flex>
    </Flex>
  );
}
