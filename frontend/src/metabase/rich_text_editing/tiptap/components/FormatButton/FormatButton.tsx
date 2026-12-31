import type React from "react";

import { Icon, Tooltip, UnstyledButton } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "./FormatButton.module.css";

interface FormatButtonProps {
  isActive: boolean;
  onClick: () => void;
  tooltip: string;
  icon?: IconName;
  text?: string;
}

export const FormatButton: React.FC<FormatButtonProps> = ({
  isActive,
  onClick,
  tooltip,
  icon,
  text,
}) => {
  const hasLabel = icon != null && text != null;

  return (
    <Tooltip label={tooltip} position="top">
      <UnstyledButton
        w={hasLabel ? undefined : "32px"}
        px={hasLabel ? "sm" : undefined}
        h="32px"
        display="flex"
        c={isActive ? "core-brand" : "text-primary"}
        bg={isActive ? "background_page-secondary" : "transparent"}
        fz={14}
        fw="bold"
        className={S.button}
        onClick={onClick}
      >
        {icon && <Icon name={icon} size={16} />}
        {(hasLabel || !icon) && text}
      </UnstyledButton>
    </Tooltip>
  );
};
