import { type ReactNode, useCallback, useState } from "react";

import { Box, Ellipsified, Flex, Icon, type IconProps, rem } from "metabase/ui";

import { LegendLabel } from "../legend/LegendLabel";

import S from "./ScalarValue.module.css";

const WRAPPING_TITLE_LINE_HEIGHT = rem(20);

interface ScalarTitleProps {
  size?: "sm" | "md";
  maxLines?: 1 | 2;
  children: ReactNode;
  icon?: IconProps | null;
  getHref?: () => string | undefined;
  onSelectTitle?: () => void;
}

export const ScalarTitle = ({
  size = "md",
  maxLines = 1,
  children,
  icon,
  getHref,
  onSelectTitle,
}: ScalarTitleProps) => {
  const [href, setHref] = useState(() => getHref?.());
  const computeHref = useCallback(() => {
    if (getHref) {
      setHref(getHref());
    }
  }, [getHref]);

  const canWrap = maxLines > 1;
  const title = (
    <Ellipsified
      lines={maxLines}
      tooltip={children}
      style={canWrap ? { overflowWrap: "anywhere" } : undefined}
    >
      {children}
    </Ellipsified>
  );

  return (
    <Flex
      align={canWrap ? "flex-start" : "center"}
      justify="center"
      gap="xxs"
      maw="100%"
      miw={0}
      // Only the first line takes up space, so a second line hangs below it
      // without moving what the card centers.
      h={canWrap ? WRAPPING_TITLE_LINE_HEIGHT : undefined}
      data-testid="scalar-title"
    >
      {icon && (
        <Icon
          className={S.titleIcon}
          name={icon.name}
          color={icon.color}
          size={icon.size}
          tooltip={icon.tooltip}
        />
      )}
      <Box
        fz={size}
        lh={canWrap ? WRAPPING_TITLE_LINE_HEIGHT : size}
        fw={700}
        c="text-primary"
        ta="center"
        miw={0}
      >
        {onSelectTitle ? (
          <LegendLabel
            className={S.titleLink}
            href={href}
            onClick={onSelectTitle}
            onFocus={computeHref}
            onMouseEnter={computeHref}
            onMouseDown={computeHref}
            onTouchStart={computeHref}
          >
            {title}
          </LegendLabel>
        ) : (
          title
        )}
      </Box>
    </Flex>
  );
};
