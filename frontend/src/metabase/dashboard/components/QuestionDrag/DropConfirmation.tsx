import { useWindowEvent } from "@mantine/hooks";
import { type MouseEvent, useState } from "react";
import { t } from "ttag";

import { PrototypeIcon } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import { Box, Button, Icon, Text, UnstyledButton } from "metabase/ui";
import type { DashCardId, DashboardCard } from "metabase-types/api";

import { getDashCardById } from "../../selectors";
import {
  DIMENSION_ICONS,
  DIMENSION_TYPES,
  toColumnLabel,
} from "../CardQuerySidebar/CardDataEditor";
import { PickerPopover } from "../CardQuerySidebar/PickerMenu";
import { applyCardDraft } from "../CardQuerySidebar/actions";
import {
  type CardDraft,
  getBreakoutLabel,
  getBreakoutType,
  getGroupingChoices,
  getXAxisChoiceKey,
  setXAxis,
} from "../CardQuerySidebar/card-draft";
import { useCardDraft } from "../CardQuerySidebar/use-card-draft";

import S from "./DropConfirmation.module.css";
import { usePendingDrop } from "./PendingDrop";

const SMALL_ICON_SIZE = 12;
const MENU_OFFSET = 4;
const MENU_WIDTH = 300;
const CHEVRON_SIZE = 10;

// What opens over the page from the card: a click in it is not a click outside the card
const OVERLAY_SELECTOR = "[role='dialog'], [role='menu'], [role='listbox']";

// The card under the confirmation is not clicked, dragged or right-clicked through it
const stopPropagation = (event: MouseEvent) => event.stopPropagation();

/**
 * PROTOTYPE ("Drop confirmation"): shown over a card that something from the "Add" side panel
 * was dropped on, before the two are merged. It asks what the merged card is grouped by, which
 * is the chart's x-axis: the grouping the merge would use by default, or any column of the
 * card's series. "Done" merges them.
 * Figma: "Replace the visualizer", node 205:26826.
 */
export function DropConfirmation({ dashcardId }: { dashcardId: DashCardId }) {
  const { pendingDrop, setPendingDrop, groupingCardId, setGroupingCardId } =
    usePendingDrop();
  if (groupingCardId === dashcardId) {
    return (
      <DropGrouping
        dashcardId={dashcardId}
        onClose={() => setGroupingCardId(null)}
      />
    );
  }
  if (pendingDrop?.dashcardId !== dashcardId) {
    return null;
  }
  return (
    <Box
      className={S.Overlay}
      data-testid="drop-confirmation"
      onMouseDown={stopPropagation}
      onClick={stopPropagation}
      onContextMenu={stopPropagation}
    >
      <GroupingForm
        dashcardId={dashcardId}
        draft={pendingDrop.draft}
        onDone={() => setPendingDrop(null)}
      />
    </Box>
  );
}

function GroupingForm({
  dashcardId,
  draft: mergedDraft,
  onDone,
}: {
  dashcardId: DashCardId;
  /** The card with what was dropped on it, grouped as the merge does by default */
  draft: CardDraft;
  onDone: () => void;
}) {
  const dispatch = useDispatch();
  const [draft, setDraft] = useState(mergedDraft);
  const [isOpen, setIsOpen] = useState(false);

  const choices = getGroupingChoices(mergedDraft);
  const items = DIMENSION_TYPES.flatMap((type) =>
    choices
      .filter((choice) => choice.type === type)
      .map((choice) => ({
        key: choice.key,
        ...toColumnLabel(choice.label, choice.series.sourceName),
        icon: DIMENSION_ICONS[type].menu,
      })),
  );
  const [xAxis] = draft.breakouts;

  return (
    <Box className={S.Form}>
      <Box className={S.Field}>
        <Text className={S.Label} id="drop-confirmation-label">
          {t`Group by`}
        </Text>
        <PickerPopover
          isOpen={isOpen}
          offset={MENU_OFFSET}
          width={MENU_WIDTH}
          sections={[{ key: "columns", items }]}
          selectedKey={getXAxisChoiceKey(draft)}
          onOpenChange={setIsOpen}
          onPick={(key) => {
            const choice = choices.find((choice) => choice.key === key);
            if (choice != null) {
              setDraft(setXAxis(mergedDraft, choice.series, choice.column));
            }
          }}
        >
          <UnstyledButton
            className={S.Select}
            role="combobox"
            aria-expanded={isOpen}
            aria-labelledby="drop-confirmation-label"
            data-active={isOpen || undefined}
            onClick={() => setIsOpen((isOpen) => !isOpen)}
          >
            {xAxis != null && (
              <PrototypeIcon
                name={DIMENSION_ICONS[getBreakoutType(draft, xAxis)].small}
                size={SMALL_ICON_SIZE}
              />
            )}
            <Text className={S.SelectValue}>
              {xAxis == null ? t`Nothing` : getBreakoutLabel(draft, xAxis)}
            </Text>
            <PrototypeIcon name="expand_small" size={SMALL_ICON_SIZE} />
          </UnstyledButton>
        </PickerPopover>
      </Box>
      <Button
        fullWidth
        variant="light"
        onClick={() => {
          dispatch(applyCardDraft({ dashcardId, draft }));
          onDone();
        }}
      >{t`Done`}</Button>
    </Box>
  );
}

/**
 * PROTOTYPE (Version C): at the bottom of a card that just took a drop from the "Add" side
 * panel, or was made by one. The drop is applied already; this offers another column to group
 * the card by, which is the chart's x-axis. A pick is applied at once. A click outside the card,
 * or Escape, puts it away.
 * Figma: "Replace the visualizer", nodes 222:4390 and 222:4395.
 */
function DropGrouping({
  dashcardId,
  onClose,
}: {
  dashcardId: DashCardId;
  onClose: () => void;
}) {
  const dashcard = useSelector((state) => getDashCardById(state, dashcardId));
  const [isOpen, setIsOpen] = useState(false);

  useWindowEvent("mousedown", (event) => {
    const isOnCardOrOverlay =
      event.target instanceof Element &&
      event.target.closest(
        `[data-dashcard-key="${dashcardId}"], ${OVERLAY_SELECTOR}`,
      ) != null;
    if (!isOnCardOrOverlay) {
      onClose();
    }
  });
  // With the columns open, Escape closes only them. Heard before the columns hear it: after
  // they close, the key would look like one pressed with the columns closed.
  useWindowEvent(
    "keydown",
    (event) => {
      if (event.key === "Escape" && !isOpen) {
        onClose();
      }
    },
    { capture: true },
  );

  if (dashcard == null) {
    return null;
  }
  return (
    <DropGroupingPicker
      dashcard={dashcard}
      isOpen={isOpen}
      onOpenChange={setIsOpen}
    />
  );
}

function DropGroupingPicker({
  dashcard,
  isOpen,
  onOpenChange,
}: {
  dashcard: DashboardCard;
  isOpen: boolean;
  onOpenChange: (isOpen: boolean) => void;
}) {
  const dispatch = useDispatch();
  const draft = useCardDraft(dashcard);
  const choices = getGroupingChoices(draft);
  // a card whose series have no column to group by, e.g. a SQL card, has nothing to offer
  if (choices.length === 0) {
    return null;
  }
  const items = DIMENSION_TYPES.flatMap((type) =>
    choices
      .filter((choice) => choice.type === type)
      .map((choice) => ({
        key: choice.key,
        ...toColumnLabel(choice.label, choice.series.sourceName),
        icon: DIMENSION_ICONS[type].menu,
      })),
  );
  const [xAxis] = draft.breakouts;

  return (
    <Box
      className={S.Grouping}
      data-testid="drop-grouping"
      onMouseDown={stopPropagation}
      onClick={stopPropagation}
      onContextMenu={stopPropagation}
    >
      <Box className={S.GroupingLabel}>
        {xAxis != null && (
          <PrototypeIcon
            name={DIMENSION_ICONS[getBreakoutType(draft, xAxis)].small}
            size={SMALL_ICON_SIZE}
          />
        )}
        <Box component="span" id={`drop-grouping-label-${dashcard.id}`}>
          {t`Group by`}
        </Box>
      </Box>
      <PickerPopover
        isOpen={isOpen}
        offset={MENU_OFFSET * 2}
        width={MENU_WIDTH}
        sections={[{ key: "columns", items }]}
        selectedKey={getXAxisChoiceKey(draft)}
        onOpenChange={onOpenChange}
        onPick={(key) => {
          const choice = choices.find((choice) => choice.key === key);
          if (choice != null) {
            dispatch(
              applyCardDraft({
                dashcardId: dashcard.id,
                draft: setXAxis(draft, choice.series, choice.column),
              }),
            );
          }
        }}
      >
        <UnstyledButton
          className={S.GroupingButton}
          aria-haspopup="listbox"
          aria-expanded={isOpen}
          aria-describedby={`drop-grouping-label-${dashcard.id}`}
          onClick={() => onOpenChange(!isOpen)}
        >
          <Box component="span" className={S.GroupingValue}>
            {xAxis == null ? t`Nothing` : getBreakoutLabel(draft, xAxis)}
          </Box>
          <Icon name="chevrondown" size={CHEVRON_SIZE} flex="none" />
        </UnstyledButton>
      </PickerPopover>
    </Box>
  );
}
