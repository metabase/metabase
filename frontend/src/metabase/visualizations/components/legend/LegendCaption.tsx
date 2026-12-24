import cx from "classnames";
import React, { useCallback, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import { Markdown } from "metabase/common/components/Markdown";
import { useTranslateContent } from "metabase/content-translation/hooks";
import CS from "metabase/css/core/index.css";
import DashboardS from "metabase/css/dashboard.module.css";
import type { IconProps } from "metabase/ui";
import { Box, Ellipsified, Flex, Icon, Menu, Tooltip } from "metabase/ui";
import { SAVING_DOM_IMAGE_OVERFLOW_VISIBLE_CLASS } from "metabase/viz-core";

import { LegendActions } from "./LegendActions";
import { LegendLabel } from "./LegendLabel";
import { LEGEND_LABEL_FONT_SIZE } from "./constants";

function shouldHideDescription(width: number | undefined) {
  const HIDE_DESCRIPTION_THRESHOLD = 100;
  return width != null && width < HIDE_DESCRIPTION_THRESHOLD;
}

/**
 * Using non-empty href will ensure that a focusable link is rendered.
 * We need a focusable element to handle onFocus.
 * (Using a div with tabIndex={0} breaks the sequence of focusable elements)
 */
const HREF_PLACEHOLDER = "#";

interface LegendCaptionProps {
  className?: string;
  title: string;
  description?: string;
  getHref?: () => string | undefined;
  /**
   * While true, the title keeps its placeholder href, since what `getHref`
   * builds it from hasn't all loaded yet. It's built once this turns false if
   * the title is hovered or focused by then.
   */
  isHrefPending?: boolean;
  icon?: IconProps | null;
  actionButtons?: React.ReactNode;
  hasInfoTooltip?: boolean;
  onSelectTitle?: () => void;
  titleMenuItems?: React.ReactNode;
  width?: number;
}

export const LegendCaption = ({
  className,
  title,
  description,
  getHref,
  isHrefPending = false,
  icon,
  actionButtons,
  hasInfoTooltip = true,
  onSelectTitle,
  width,
  titleMenuItems,
}: LegendCaptionProps) => {
  /*
   * Optimization: lazy computing the href on title focus & mouseenter only.
   * Href computation uses getNewCardUrl, which makes a few Lib calls,
   * which are expensive.
   * It's a performance issue on dashboards that have hundreds of dashcards
   * (during initial render and after changing dashboard parameters which can
   * potentially affect the href).
   */
  const [href, setHref] = useState(getHref ? HREF_PLACEHOLDER : undefined);
  const isHoveredRef = useRef(false);
  const isFocusedRef = useRef(false);

  const tc = useTranslateContent();

  const updateHref = useCallback(() => {
    if (getHref && !isHrefPending) {
      setHref(getHref());
    }
  }, [getHref, isHrefPending]);

  // A title entered while its href was pending doesn't get another
  // mouseenter or focus event, so its href is built once it can be.
  useEffect(() => {
    if (isHoveredRef.current || isFocusedRef.current) {
      updateHref();
    }
  }, [updateHref]);

  const handleFocus = useCallback(() => {
    isFocusedRef.current = true;
    updateHref();
  }, [updateHref]);

  const handleBlur = useCallback(() => {
    isFocusedRef.current = false;
  }, []);

  const handleMouseEnter = useCallback(() => {
    isHoveredRef.current = true;
    updateHref();
  }, [updateHref]);

  const handleMouseLeave = useCallback(() => {
    isHoveredRef.current = false;
  }, []);

  // A title that mounts under a resting pointer may never get a mouseenter,
  // so the first movement over it builds the href instead
  const handleMouseMove = useCallback(() => {
    if (href === HREF_PLACEHOLDER) {
      isHoveredRef.current = true;
      updateHref();
    }
  }, [href, updateHref]);

  const hasTitleMenuItems =
    titleMenuItems && React.Children.count(titleMenuItems) > 1;

  const titleElement = (
    <LegendLabel
      className={cx(
        CS.flex,
        CS.alignCenter,
        CS.overflowHidden,
        DashboardS.fullscreenNormalText,

        // html2canvas doesn't support `text-overflow: ellipsis` (#45499) https://github.com/niklasvh/html2canvas/issues/324
        SAVING_DOM_IMAGE_OVERFLOW_VISIBLE_CLASS,
      )}
      href={hasTitleMenuItems ? undefined : href}
      onClick={hasTitleMenuItems ? undefined : onSelectTitle}
      onFocus={handleFocus}
      onBlur={handleBlur}
      onMouseEnter={handleMouseEnter}
      onMouseLeave={handleMouseLeave}
      onMouseMove={handleMouseMove}
    >
      <Ellipsified
        data-testid="legend-caption-title"
        className={SAVING_DOM_IMAGE_OVERFLOW_VISIBLE_CLASS}
        fz={LEGEND_LABEL_FONT_SIZE}
      >
        {tc(title)}
      </Ellipsified>
      {title && hasTitleMenuItems && (
        <Icon
          className={cx(CS.ml1, CS.flexNoShrink)}
          name="chevrondown"
          size={10}
          mr={10}
        />
      )}
    </LegendLabel>
  );

  return (
    <Flex
      className={className}
      align="center"
      miw={0}
      data-testid="legend-caption"
    >
      {icon && (
        <Icon
          {...icon}
          className={cx(CS.flexNoShrink, icon.className)}
          mr="xxs"
        />
      )}
      {hasTitleMenuItems ? (
        <Menu>
          <Menu.Target>{titleElement}</Menu.Target>
          <Menu.Dropdown data-testid="legend-caption-menu">
            <Menu.Label>{t`Questions in this card`}</Menu.Label>
            {titleMenuItems}
          </Menu.Dropdown>
        </Menu>
      ) : (
        titleElement
      )}
      {hasInfoTooltip && description && !shouldHideDescription(width) && (
        <Tooltip
          label={
            <Markdown dark compact disallowHeading unstyleLinks lineClamp={8}>
              {tc(description)}
            </Markdown>
          }
          maw="22em"
        >
          <Box
            component="span"
            className={cx(
              CS.textSecondaryHoverPrimary,
              CS.hoverChild,
              CS.hoverChildSmooth,
            )}
            mt="3px"
            mr="lg"
            ml="xxs"
          >
            <Icon name="info" />
          </Box>
        </Tooltip>
      )}
      {actionButtons && <LegendActions>{actionButtons}</LegendActions>}
    </Flex>
  );
};
