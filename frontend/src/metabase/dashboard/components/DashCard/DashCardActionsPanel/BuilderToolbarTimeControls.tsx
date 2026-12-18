import cx from "classnames";
import { Fragment } from "react";
import { t } from "ttag";

import expandSmallIcon from "metabase/prototype_img/icons/Icon=expand-small.svg?source";
import { useDispatch } from "metabase/redux";
import { Box, Menu, UnstyledButton } from "metabase/ui";
import type { DashboardCard } from "metabase-types/api";

import { applyCardDraft } from "../../CardQuerySidebar/actions";
import {
  type CardView,
  type TimeRange,
  type TimeUnit,
  hasTimeBreakout,
  setView,
} from "../../CardQuerySidebar/card-draft";
import { useCardDraft } from "../../CardQuerySidebar/use-card-draft";

import S from "./DashCardActionsPanel.module.css";

// The icon is a mask, not an image, so that it takes a color of the theme. The file is inlined:
// see PrototypeIcon for why it isn't emitted.
const EXPAND_ICON_MASK = `url("data:image/svg+xml;utf8,${encodeURIComponent(expandSmallIcon)}")`;

export type Choice<T> = { value: T; label: string };

// a line separates two runs
export const getRangeChoices = (): Choice<TimeRange>[][] => [
  [{ value: "all", label: t`All time` }],
  [
    { value: "today", label: t`Today` },
    { value: "yesterday", label: t`Yesterday` },
    { value: "previous-week", label: t`Previous week` },
    { value: "previous-7-days", label: t`Previous 7 days` },
    { value: "previous-30-days", label: t`Previous 30 days` },
  ],
  [
    { value: "previous-month", label: t`Previous month` },
    { value: "previous-3-months", label: t`Previous 3 months` },
    { value: "previous-12-months", label: t`Previous 12 months` },
  ],
];

export const getUnitChoices = (): Choice<TimeUnit>[][] => [
  [
    { value: "minute", label: t`Minute` },
    { value: "hour", label: t`Hour` },
    { value: "day", label: t`Day` },
    { value: "week", label: t`Week` },
    { value: "month", label: t`Month` },
    { value: "quarter", label: t`Quarter` },
    { value: "year", label: t`Year` },
  ],
];

export const getUnitButtonLabels = (): Record<TimeUnit, string> => ({
  minute: t`by minute`,
  hour: t`by hour`,
  day: t`by day`,
  week: t`by week`,
  month: t`by month`,
  quarter: t`by quarter`,
  year: t`by year`,
});

/**
 * PROTOTYPE: the dates shown and the time unit of a card grouped by time, in the card's toolbar.
 * Nothing for a card with no time grouping.
 * Figma: "Replace the visualizer", nodes 156:25031 and 156:25176.
 */
export function BuilderToolbarTimeControls({
  dashcard,
}: {
  dashcard: DashboardCard;
}) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  if (!hasTimeBreakout(draft)) {
    return null;
  }

  const handleChange = (change: Partial<CardView>) =>
    dispatch(
      applyCardDraft({
        dashcardId: dashcard.id,
        draft: setView(draft, change),
      }),
    );

  const rangeChoices = getRangeChoices();
  const rangeLabel = rangeChoices
    .flat()
    .find((choice) => choice.value === draft.view.range)?.label;

  return (
    <>
      <ToolbarSelect
        label={t`Dates shown`}
        buttonText={rangeLabel ?? t`All time`}
        choices={rangeChoices}
        value={draft.view.range}
        onChange={(range) => handleChange({ range })}
      />
      <ToolbarSelect
        label={t`Time unit`}
        buttonText={getUnitButtonLabels()[draft.view.unit]}
        choices={getUnitChoices()}
        value={draft.view.unit}
        onChange={(unit) => handleChange({ unit })}
      />
    </>
  );
}

function ToolbarSelect<T extends string>({
  label,
  buttonText,
  choices,
  value,
  onChange,
}: {
  label: string;
  buttonText: string;
  choices: Choice<T>[][];
  value: T;
  onChange: (value: T) => void;
}) {
  return (
    <Menu position="bottom-start">
      <Menu.Target>
        <UnstyledButton
          className={cx(S.BuilderToolbarButton, S.isSelect)}
          aria-label={label}
        >
          {buttonText}
          <Box
            component="span"
            className={S.BuilderToolbarSelectIcon}
            style={{ maskImage: EXPAND_ICON_MASK }}
            aria-hidden
          />
        </UnstyledButton>
      </Menu.Target>
      <Menu.Dropdown miw="11rem" aria-label={label}>
        {choices.map((run, index) => (
          <Fragment key={index}>
            {index > 0 && <Menu.Divider />}
            {run.map((choice) => (
              <Menu.Item
                key={choice.value}
                aria-current={choice.value === value || undefined}
                className={cx({
                  [S.MenuItemSelected]: choice.value === value,
                })}
                onClick={() => onChange(choice.value)}
              >
                {choice.label}
              </Menu.Item>
            ))}
          </Fragment>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}
