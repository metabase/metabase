import cx from "classnames";
import { Fragment } from "react";
import { t } from "ttag";

import { supportsInlineParameters } from "metabase/dashboard/utils";
import type { NewParameterOpts } from "metabase/parameters/utils/dashboards";
import {
  PROTOTYPE_VERSION,
  PrototypeIcon,
  usePrototypeSetting,
} from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import { Box, Icon, Menu, UnstyledButton } from "metabase/ui";
import {
  isQuestionDashCard,
  isVirtualDashCard,
} from "metabase/utils/dashboard";
import { getVisualizationRaw, isCartesianChart } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type { DashCardSeries, DashboardCard } from "metabase-types/api";

import { applyCardDraft } from "../../CardQuerySidebar/actions";
import {
  type CardView,
  hasTimeBreakout,
  setView,
} from "../../CardQuerySidebar/card-draft";
import { useCardDraft } from "../../CardQuerySidebar/use-card-draft";
import { canEditQuestion } from "../DashCardMenu/utils";

import { AddFilterSubMenu, getGoToLink } from "./BuilderToolbarMoreMenu";
import {
  type Choice,
  getRangeChoices,
  getUnitButtonLabels,
  getUnitChoices,
} from "./BuilderToolbarTimeControls";
import S from "./DashCardActionsPanel.module.css";

const MENU_WIDTH = 256;

/** Under the card's menu button, from the button's left edge */
const BUTTON_MENU_POSITION = { x: 11, y: 32 };

/** Where the menu opens: where the card was right-clicked, from the card's top left corner */
export type ContextMenuPosition = { x: number; y: number };

interface Props {
  position: ContextMenuPosition | null;
  /**
   * Version C: the card has a button in its top left corner that opens the menu under it, and
   * closes it again. Figma: "Replace the visualizer", node 221:4348.
   */
  onOpenFromButton?: (position: ContextMenuPosition | null) => void;
  series: DashCardSeries;
  dashcard: DashboardCard;
  question: Question | null;
  isLoading: boolean;
  isTrashedOnRemove: boolean;
  onClose: () => void;
  onDuplicate: () => void;
  onRemove: (dashcard: DashboardCard) => void;
  onAddClickBehavior: () => void;
  onAddParameter: (options: NewParameterOpts) => void;
  /** Starts editing an embed or a link card */
  onEditContent?: () => void;
}

const capitalize = (text: string) =>
  text.charAt(0).toUpperCase() + text.slice(1);

/**
 * PROTOTYPE (Version B): the menu of a card that is right-clicked in "Build". It has what the
 * card's hover toolbar had: the dates shown and the time unit of a chart over time, "Duplicate",
 * "Add click behavior", "Add a filter" and "Delete".
 * Figma: "Replace the visualizer", node 182:18130.
 */
export function CardContextMenu({
  position,
  onOpenFromButton,
  series,
  dashcard,
  question,
  isLoading,
  isTrashedOnRemove,
  onClose,
  onDuplicate,
  onRemove,
  onAddClickBehavior,
  onAddParameter,
  onEditContent,
}: Props) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const goToLink = getGoToLink(draft);

  const display = series[0]?.card.display ?? dashcard.card.display;
  // the same rules as the toolbar this menu replaces
  const hasTimeControls =
    isQuestionDashCard(dashcard) &&
    display != null &&
    (isCartesianChart(display) || display === "scalar") &&
    hasTimeBreakout(draft);
  const canAddClickBehavior =
    !isVirtualDashCard(dashcard) &&
    getVisualizationRaw(series)?.disableClickBehavior !== true;
  // Version C ("Card filters") adds filters in the card's panel instead
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const canAddFilter =
    version !== "c" &&
    supportsInlineParameters(dashcard) &&
    isQuestionDashCard(dashcard) &&
    question != null &&
    canEditQuestion(question);

  const handleViewChange = (change: Partial<CardView>) =>
    dispatch(
      applyCardDraft({
        dashcardId: dashcard.id,
        draft: setView(draft, change),
      }),
    );

  const rangeChoices = getRangeChoices();
  const rangeLabel =
    rangeChoices.flat().find((choice) => choice.value === draft.view.range)
      ?.label ?? t`All time`;

  return (
    <>
      {onOpenFromButton != null && (
        <UnstyledButton
          className={S.MenuButton}
          aria-label={t`Card actions`}
          aria-haspopup="menu"
          aria-expanded={position != null}
          // a press on the button doesn't start dragging the card, and isn't a press outside
          // the open menu, which would close it before the click opens it again
          onMouseDown={(event) => event.stopPropagation()}
          onClick={() =>
            onOpenFromButton(position == null ? BUTTON_MENU_POSITION : null)
          }
        >
          <Icon name="ellipsis" size={12} />
        </UnstyledButton>
      )}
      <Menu
        opened={position != null}
        position="bottom-start"
        offset={0}
        width={MENU_WIDTH}
        onChange={(isOpen) => {
          if (!isOpen) {
            onClose();
          }
        }}
      >
        <Menu.Target>
          {/* a point, where the card was right-clicked: the menu opens from it */}
          <Box
            className={S.ContextMenuAnchor}
            style={{ left: position?.x ?? 0, top: position?.y ?? 0 }}
          />
        </Menu.Target>
        <Menu.Dropdown
          data-testid="card-context-menu"
          // a press in the menu doesn't start dragging the card under it
          onMouseDown={(event) => event.stopPropagation()}
        >
          {hasTimeControls && (
            <>
              <Menu.Label>{t`Display`}</Menu.Label>
              <ChoiceSubMenu
                label={t`Dates shown`}
                text={rangeLabel}
                choices={rangeChoices}
                value={draft.view.range}
                onChange={(range) => handleViewChange({ range })}
              />
              <ChoiceSubMenu
                label={t`Time unit`}
                text={capitalize(getUnitButtonLabels()[draft.view.unit])}
                choices={getUnitChoices()}
                value={draft.view.unit}
                onChange={(unit) => handleViewChange({ unit })}
              />
              <Menu.Divider />
            </>
          )}
          {onEditContent != null && (
            <Menu.Item
              leftSection={<Icon name="pencil" />}
              onClick={onEditContent}
            >{t`Edit`}</Menu.Item>
          )}
          <Menu.Item
            leftSection={<PrototypeIcon name="copy" />}
            disabled={isLoading}
            onClick={onDuplicate}
          >{t`Duplicate`}</Menu.Item>
          {canAddClickBehavior && (
            <Menu.Item
              leftSection={<Icon name="click" />}
              onClick={onAddClickBehavior}
            >{t`Add click behavior`}</Menu.Item>
          )}
          {canAddFilter && (
            <AddFilterSubMenu
              icon={<PrototypeIcon name="filter" />}
              onAdd={onAddParameter}
            />
          )}
          {goToLink != null && (
            <Menu.Item
              component="a"
              href={goToLink.url}
              target="_blank"
              rel="noreferrer"
              leftSection={<Icon name="external" />}
            >
              {goToLink.label}
            </Menu.Item>
          )}
          <Menu.Divider />
          <Menu.Item
            leftSection={<PrototypeIcon name="trash" />}
            onClick={() => onRemove(dashcard)}
          >
            {isTrashedOnRemove ? t`Remove and trash` : t`Delete`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
    </>
  );
}

/** An item that shows the choice made now, and opens the choices to pick another. */
function ChoiceSubMenu<T extends string>({
  label,
  text,
  choices,
  value,
  onChange,
}: {
  label: string;
  text: string;
  choices: Choice<T>[][];
  value: T;
  onChange: (value: T) => void;
}) {
  return (
    <Menu.Sub>
      <Menu.Sub.Target>
        <Menu.Sub.Item aria-label={`${label}: ${text}`}>{text}</Menu.Sub.Item>
      </Menu.Sub.Target>
      <Menu.Sub.Dropdown miw="11rem" aria-label={label}>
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
      </Menu.Sub.Dropdown>
    </Menu.Sub>
  );
}
