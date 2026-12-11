import cx from "classnames";
import type { Ref } from "react";
import { t } from "ttag";

import {
  ActionIcon,
  Ellipsified,
  Group,
  Icon,
  UnstyledButton,
} from "metabase/ui";

import D from "../SegmentDropTarget.module.css";

import S from "./EventDefinitionSummary.module.css";

/** A segment drag over the summary, which it can land on. */
type EventDefinitionSummaryDrop = {
  isOver: boolean;
  /** What dropping the segment does, shown while it's over the summary. */
  label: string;
};

type EventDefinitionSummaryProps = {
  ref?: Ref<HTMLDivElement>;
  /** The event's name, or `null` without an event. */
  name: string | null;
  /** Shown without an event. */
  placeholder: string;
  /** Set while a segment is being dragged. */
  drop?: EventDefinitionSummaryDrop;
  onEdit: () => void;
  /** Omitted when there's nothing to remove. */
  onRemove?: () => void;
};

/**
 * A collapsed event definition: its name, which opens it for editing, and a
 * remove button. Without an event, a dashed well with the placeholder.
 */
export const EventDefinitionSummary = ({
  ref,
  name,
  placeholder,
  drop,
  onEdit,
  onRemove,
}: EventDefinitionSummaryProps) => {
  const isDropOver = drop?.isOver ?? false;
  return (
    <Group
      ref={ref}
      className={cx(S.root, D.target)}
      data-empty={name === null}
      data-drop-active={drop !== undefined}
      data-drop-over={isDropOver}
      gap="xs"
      wrap="nowrap"
      h="2.5rem"
      px="sm"
      bdrs="sm"
    >
      <UnstyledButton
        className={S.editButton}
        flex={1}
        miw={0}
        onClick={onEdit}
      >
        <Ellipsified c={getTextColor(name, isDropOver)}>
          {isDropOver ? drop?.label : (name ?? placeholder)}
        </Ellipsified>
      </UnstyledButton>
      {onRemove && (
        <ActionIcon variant="subtle" aria-label={t`Remove`} onClick={onRemove}>
          <Icon name="close" c="icon-secondary" />
        </ActionIcon>
      )}
    </Group>
  );
};

const getTextColor = (name: string | null, isDropOver: boolean) => {
  if (isDropOver) {
    return "text-brand";
  }
  return name !== null ? "text-primary" : "text-secondary";
};
