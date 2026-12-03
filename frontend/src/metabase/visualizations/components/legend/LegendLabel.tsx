import { useMergedRef } from "@mantine/hooks";
import cx from "classnames";
import {
  type FocusEventHandler,
  type MouseEvent,
  type MouseEventHandler,
  type ReactNode,
  type TouchEventHandler,
  forwardRef,
  useCallback,
} from "react";

import type { LinkProps } from "metabase/common/components/Link";
import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { UnstyledButton } from "metabase/ui";

import S from "./LegendLabel.module.css";

interface Props {
  children: ReactNode;
  className?: string;
  href?: LinkProps["to"];
  onClick?: MouseEventHandler;
  onFocus: FocusEventHandler;
  onMouseEnter: MouseEventHandler;
  onMouseDown?: MouseEventHandler;
  onTouchStart?: TouchEventHandler;
}

// eslint-disable-next-line react/display-name
export const LegendLabel = forwardRef<HTMLElement, Props>(
  (
    {
      children,
      className,
      href,
      onClick,
      onFocus,
      onMouseEnter,
      onMouseDown,
      onTouchStart,
    }: Props,
    ref,
  ) => {
    const setLabelRef = useMergedRef(ref);
    const handleLinkClick = useCallback(
      (event: MouseEvent) => {
        // Prefer programmatic onClick handling over native browser's href handling.
        // This helps to avoid e.g. 2 tabs opening when ctrl + clicking the link.
        event.preventDefault();
        onClick?.(event);
      },
      [onClick],
    );

    const labelClassName = cx(CS.textPrimary, CS.textBold, className, {
      [S.link]: onClick,
      [CS.cursorPointer]: onClick,
      [CS.textBrandHover]: onClick,
    });

    if (!onClick) {
      return (
        <div
          ref={setLabelRef}
          className={labelClassName}
          onFocus={onFocus}
          onMouseEnter={onMouseEnter}
          onMouseDown={onMouseDown}
          onTouchStart={onTouchStart}
          data-testid="legend-label"
          data-is-clickable={Boolean(onClick)}
        >
          {children}
        </div>
      );
    }

    // If we are in the Embedding SDK, we should not be using the
    // Link component, as internal links would be inaccessible.
    if (!href || isEmbeddingSdk()) {
      return (
        <UnstyledButton
          ref={setLabelRef}
          type="button"
          className={labelClassName}
          onClick={href ? handleLinkClick : onClick}
          onFocus={onFocus}
          onMouseEnter={onMouseEnter}
          onMouseDown={onMouseDown}
          onTouchStart={onTouchStart}
          data-testid="legend-label"
          data-is-clickable={Boolean(onClick)}
        >
          {children}
        </UnstyledButton>
      );
    }

    return (
      <Link
        ref={setLabelRef}
        className={labelClassName}
        to={href}
        onClick={handleLinkClick}
        onFocus={onFocus}
        onMouseEnter={onMouseEnter}
        onMouseDown={onMouseDown}
        onTouchStart={onTouchStart}
        data-testid="legend-label"
        data-is-clickable={Boolean(onClick)}
      >
        {children}
      </Link>
    );
  },
);
