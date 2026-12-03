/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import { type MouseEvent, useCallback, useEffect, useRef } from "react";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { Box, Flex, Icon } from "metabase/ui";
import { assignLazily } from "metabase/utils/merge-lazily";
import { checkNotNull } from "metabase/utils/types";
import { formatValue } from "metabase/value-formatting";
import { GoalResolvingState } from "metabase/visualizations/components/GoalResolvingState";
import { GoalWarningIcon } from "metabase/visualizations/components/GoalWarning";
import { useResolvedGoalValues } from "metabase/visualizations/hooks/use-resolved-goal-values";
import type { VisualizationProps } from "metabase/visualizations/types";
import { getGoalErrors } from "metabase/viz-core";

import {
  PROGRESS_CHART_DEFINITION,
  getProgressGoalSettingsSection,
} from "./definition";
import {
  calculateProgressMetrics,
  extractProgressValue,
  findProgressColumn,
  getGoalValue,
  getProgressColors,
  getProgressMessage,
} from "./utils";

const BORDER_RADIUS = 5;
const MAX_BAR_HEIGHT = 65;
const MIN_BAR_HEIGHT = 30;
const COMPONENT_HEIGHT_TO_MIN_BAR_HEIGHT = 99;

function ProgressComponent(props: VisualizationProps) {
  const {
    className,
    isMobile,
    isQueryBuilder,
    series: [{ data }],
    settings,
    onOpenChartSettings,
    onVisualizationClick,
    visualizationIsClickable,
  } = props;
  const { rows, cols } = data;

  const goalSetting = settings["progress.goal"];
  const goalData = useResolvedGoalValues(data, [goalSetting ?? null]);

  const rootRef = useRef<HTMLDivElement>(null);
  const containerRef = useRef<HTMLDivElement>(null);
  const labelRef = useRef<HTMLDivElement>(null);
  const pointerRef = useRef<HTMLDivElement>(null);
  const barRef = useRef<HTMLDivElement | HTMLButtonElement>(null);
  const setBarRef = useCallback(
    (element: HTMLDivElement | HTMLButtonElement | null) => {
      barRef.current = element;
    },
    [],
  );

  const valueField = settings["progress.value"];
  const column = findProgressColumn(cols, valueField);
  const columnIndex = column
    ? cols.findIndex((col) => col.name === column.name)
    : -1;

  const value = extractProgressValue(rows, columnIndex);
  const hasGoalErrors =
    goalData.status === "resolved" &&
    getGoalErrors(goalData.results).length > 0;
  const goal =
    goalData.status === "resolved"
      ? getGoalValue(goalSetting, data, goalData.sourceResults)
      : 0;

  const metrics = calculateProgressMetrics(value, goal);
  const { hasValidValue, hasValidGoal, barPercent, arrowPercent } = metrics;

  const mainColor = settings["progress.color"];
  const colors = getProgressColors(mainColor, value, goal);
  const progressColor = colors.foreground;
  const restColor = colors.background;
  const arrowColor = colors.pointer;

  const barMessage = getProgressMessage(metrics);

  const clickContext = { value, column, settings };
  const isClickable =
    onVisualizationClick != null && visualizationIsClickable(clickContext);

  const columnSettings = column && settings.column && settings.column(column);
  const valueLabel = hasValidValue
    ? formatValue(value, columnSettings)
    : t`No data`;

  const handleClick = (
    event: MouseEvent<HTMLDivElement | HTMLButtonElement>,
  ) => {
    const clickData = {
      ...clickContext,
      event: event.nativeEvent,
      ...(event.detail === 0 && { element: event.currentTarget }),
    };
    if (onVisualizationClick && visualizationIsClickable(clickData)) {
      onVisualizationClick(clickData);
    }
  };

  const hasGoalWarning = isQueryBuilder && hasGoalErrors && onOpenChartSettings;
  const handleGoalWarningClick = () => {
    return onOpenChartSettings?.({
      initialChartSettings: { section: getProgressGoalSettingsSection() },
    });
  };

  const cardHeight = props?.gridSize?.height;

  const update = useCallback(() => {
    const root = rootRef.current;
    const pointer = pointerRef.current;
    const label = labelRef.current;
    const container = containerRef.current;
    const bar = barRef.current;

    if (!bar || !root || !pointer || !container || !label) {
      return;
    }

    // Safari not respecting `height: 25%` so just do it here ¯\_(ツ)_/¯
    // we have to reset height before we can calculate new height
    bar.style.height = "0px";
    bar.style.height = computeBarHeight({
      cardHeight,
      componentHeight: root.clientHeight,
      isMobile,
    });

    // reset the pointer transform for these computations
    pointer.style.transform = "";

    // position the label
    const containerWidth = container.offsetWidth;
    const labelWidth = label.offsetWidth;
    const pointerWidth = pointer.offsetWidth;
    const pointerCenter = pointer.offsetLeft + pointerWidth / 2;
    const minOffset = -pointerWidth / 2 + BORDER_RADIUS;
    if (pointerCenter - labelWidth / 2 < minOffset) {
      label.style.left = minOffset + "px";
      label.style.right = "";
    } else if (pointerCenter + labelWidth / 2 > containerWidth - minOffset) {
      label.style.left = "";
      label.style.right = minOffset + "px";
    } else {
      label.style.left = pointerCenter - labelWidth / 2 + "px";
      label.style.right = "";
    }

    // shift pointer at ends inward to line up with border radius
    if (pointerCenter < BORDER_RADIUS) {
      pointer.style.transform = "translate(" + BORDER_RADIUS + "px,0)";
    } else if (pointerCenter > containerWidth - 5) {
      pointer.style.transform = "translate(-" + BORDER_RADIUS + "px,0)";
    }
  }, [cardHeight, isMobile]);

  useEffect(() => {
    update();
  });

  if (goalData.status === "resolving") {
    return <GoalResolvingState className={className} />;
  }

  return (
    <div
      ref={rootRef}
      className={cx(className, CS.flex, CS.layoutCentered)}
      data-testid="progress-bar-root"
    >
      <div
        className={cx(
          CS.flexFull,
          CS.fullHeight,
          CS.flex,
          CS.flexColumn,
          CS.justifyCenter,
        )}
        style={{ padding: 10, paddingTop: 0 }}
      >
        <div
          ref={containerRef}
          className={cx(CS.relative, CS.textBold, CS.textMedium)}
          style={{ height: 20 }}
        >
          <div ref={labelRef} style={{ position: "absolute" }}>
            {valueLabel}
          </div>
        </div>
        <div className={CS.relative} style={{ height: 10, marginBottom: 5 }}>
          <div
            ref={pointerRef}
            style={{
              width: 0,
              height: 0,
              position: "absolute",
              left: arrowPercent * 100 + "%",
              marginLeft: -10,
              borderLeft: "10px solid transparent",
              borderRight: "10px solid transparent",
              borderTop: "10px solid " + arrowColor,
            }}
          />
        </div>
        <Box
          component={isClickable ? "button" : "div"}
          ref={setBarRef}
          type={isClickable ? "button" : undefined}
          aria-label={
            isClickable ? t`Explore progress: ${String(valueLabel)}` : undefined
          }
          className={cx(CS.relative, { [CS.cursorPointer]: isClickable })}
          style={{
            backgroundColor: restColor,
            borderRadius: BORDER_RADIUS,
            overflow: "hidden",
            padding: 0,
          }}
          data-testid="progress-bar"
          onClick={isClickable ? handleClick : undefined}
        >
          <span
            style={{
              display: "block",
              backgroundColor: progressColor,
              width: barPercent * 100 + "%",
              height: "100%",
            }}
          />
          {barMessage && (
            <span
              className={cx(
                CS.flex,
                CS.alignCenter,
                CS.absolute,
                CS.spread,
                CS.textWhite,
                CS.textBold,
                CS.px2,
              )}
            >
              <IconWithBorder />
              <span className={CS.pl2}>{barMessage}</span>
            </span>
          )}
        </Box>
        <div className={CS.mt1}>
          <span className={CS.floatLeft}>0</span>
          <Flex className={CS.floatRight} align="center" gap="xs">
            {hasGoalWarning && (
              <GoalWarningIcon source="goal" onClick={handleGoalWarningClick} />
            )}
            {hasValidGoal
              ? t`Goal ${formatValue(goal, columnSettings)}`
              : t`Goal: Not set`}
          </Flex>
        </div>
      </div>
    </div>
  );
}

const minSize = checkNotNull(PROGRESS_CHART_DEFINITION.minSize);

function computeBarHeight({
  cardHeight,
  componentHeight,
  isMobile,
}: {
  cardHeight: number | undefined;
  componentHeight: number;
  isMobile: boolean;
}) {
  if (!cardHeight) {
    return `${MAX_BAR_HEIGHT}px`;
  }

  const isSmallCard = cardHeight === minSize.height;
  if (isSmallCard && !isMobile) {
    const computedHeight =
      MIN_BAR_HEIGHT + (componentHeight - COMPONENT_HEIGHT_TO_MIN_BAR_HEIGHT);
    return `${Math.min(MAX_BAR_HEIGHT, computedHeight)}px`;
  }

  return `${MAX_BAR_HEIGHT}px`;
}

export function IconWithBorder() {
  return (
    <Flex
      component="span"
      align="center"
      justify="center"
      bdrs="99px"
      bd="2px solid currentcolor"
    >
      <Icon name="check" />
    </Flex>
  );
}

export const Progress = assignLazily(
  ProgressComponent,
  PROGRESS_CHART_DEFINITION,
);
