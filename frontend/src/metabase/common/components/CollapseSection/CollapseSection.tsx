import {
  type HTMLAttributes,
  type KeyboardEvent,
  useCallback,
  useId,
  useState,
} from "react";

import { Flex, Icon, rem } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "./CollapseSection.module.css";

type IconVariant = "right-down" | "up-down";

const ICON_VARIANTS: Record<
  IconVariant,
  { collapsed: IconName; expanded: IconName }
> = {
  "right-down": {
    collapsed: "chevronright",
    expanded: "chevrondown",
  },
  "up-down": {
    collapsed: "chevrondown",
    expanded: "chevronup",
  },
};

type CollapseSectionProps = {
  children?: React.ReactNode;
  className?: string;
  header?: React.ReactNode;
  headerClass?: string;
  bodyClass?: string;
  initialState?: "expanded" | "collapsed";
  iconVariant?: IconVariant;
  iconPosition?: "left" | "right";
  iconSize?: number;
  onToggle?: (nextState: boolean) => void;
  rightAction?: React.ReactNode;
} & Omit<HTMLAttributes<HTMLDivElement>, "onToggle">;

export const CollapseSection = ({
  initialState = "collapsed",
  iconVariant = "right-down",
  iconPosition = "left",
  iconSize = 12,
  header,
  headerClass,
  className,
  bodyClass,
  children,
  onToggle,
  rightAction,
  ...props
}: CollapseSectionProps) => {
  const [isExpanded, setIsExpanded] = useState(initialState === "expanded");
  const buttonId = useId();
  const regionId = useId();

  const toggle = useCallback(() => {
    const nextState = !isExpanded;
    setIsExpanded(!isExpanded);
    onToggle?.(nextState);
  }, [isExpanded, onToggle]);

  const onKeyDown = useCallback(
    (e: KeyboardEvent<HTMLDivElement>) => {
      if (e.nativeEvent.isComposing || e.target !== e.currentTarget) {
        return;
      }
      if (e.key === "Enter" || e.key === " ") {
        e.preventDefault();
        if (!e.repeat) {
          toggle();
        }
      }
    },
    [toggle],
  );

  const { collapsed, expanded } = ICON_VARIANTS[iconVariant];
  const headerIcon = (
    <Icon name={isExpanded ? expanded : collapsed} size={iconSize} />
  );

  return (
    <div className={className} {...props}>
      <Flex className={headerClass} align="center" mih={rem(28)}>
        <Flex
          id={buttonId}
          className={S.header}
          role="button"
          tabIndex={0}
          align="center"
          mih={rem(28)}
          flex={1}
          gap="sm"
          aria-expanded={isExpanded}
          aria-controls={regionId}
          onKeyDown={onKeyDown}
          onClick={toggle}
        >
          {iconPosition === "left" && headerIcon}
          <Flex component="span" align="center">
            {header}
          </Flex>
          {iconPosition === "right" && headerIcon}
        </Flex>
        {rightAction && <div>{rightAction}</div>}
      </Flex>
      {isExpanded && (
        <div
          id={regionId}
          role="region"
          aria-labelledby={buttonId}
          className={bodyClass}
        >
          {children}
        </div>
      )}
    </div>
  );
};
