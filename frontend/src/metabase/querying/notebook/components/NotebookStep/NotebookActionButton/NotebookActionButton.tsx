import cx from "classnames";

import { Flex, Icon, Tooltip, UnstyledButton } from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type { IconName } from "metabase-types/api";

import S from "./NotebookActionButton.module.css";

interface NotebookActionButtonProps {
  className?: string;
  icon?: IconName;
  title: string;
  color: ColorName;
  secondary?: boolean;
  large?: boolean;
  disabled?: boolean;
  onClick: () => void;
}

export function NotebookActionButton({
  className,
  icon,
  title,
  color,
  secondary,
  large,
  disabled,
  onClick,
  ...props
}: NotebookActionButtonProps) {
  const label = large ? title : undefined;

  const button = (
    <UnstyledButton
      className={cx(
        S.ColorButton,
        {
          [S.secondary]: secondary,
          [S.large]: large,
          [S.small]: !large,
        },
        className,
      )}
      aria-label={label}
      aria-disabled={disabled || undefined}
      data-disabled={disabled || undefined}
      onClick={disabled ? undefined : onClick}
      style={{
        "--notebook-action-button-color": `var(--mb-color-${color})`,
      }}
      {...props}
    >
      {large ? (
        <Flex direction="column" align="center" miw="60px">
          {icon && <Icon name={icon} size={20} />}
          {label && <span className={S.label}>{label}</span>}
        </Flex>
      ) : (
        icon && <Icon name={icon} size={16} />
      )}
    </UnstyledButton>
  );

  return large ? button : <Tooltip label={title}>{button}</Tooltip>;
}
