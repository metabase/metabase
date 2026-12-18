import cx from "classnames";
import { type ComponentType, useRef, useState } from "react";

import type { MeasureCreateStyle } from "metabase/common/metrics/definition-prototype";
import { Popover } from "metabase/ui";

import ExplorerS from "../../explorer_v3/Explorer.module.css";
import { DROPDOWN_WIDTH } from "../../explorer_v3/TokenBar";
import { useInlineMeasures } from "../inlineCreate";

import { DrillInBody } from "./DrillInBody";
import S from "./MeasurePopover.module.css";
import {
  type MeasureBodyProps,
  type MeasureDefinition,
  suggestedName,
  toExpressionId,
} from "./measureDefinition";

export type PopoverStyle = Exclude<
  MeasureCreateStyle,
  | "inline"
  | "inline-expression"
  | "pill-expression"
  | "expression-popover"
  | "formula"
  | "sidebar"
>;

/** The popover New measure opens in; Bar below has none. */
export function popoverStyleOf(style: MeasureCreateStyle): PopoverStyle | null {
  switch (style) {
    case "inline":
    case "inline-expression":
    case "pill-expression":
    case "expression-popover":
    case "formula":
    case "sidebar":
      return null;
    default:
      return style;
  }
}

const SAVE_ERROR = "Couldn't save the measure.";

const BODIES: Record<PopoverStyle, ComponentType<MeasureBodyProps>> = {
  drill: DrillInBody,
};

/**
 * Popover steps: New measure made in a popover under a placeholder pill, so
 * the bar keeps its shape. Saves the measure to the library for real.
 */
export function MeasurePopover({
  style,
  initialName,
  onCreated,
  onCancel,
}: {
  style: PopoverStyle;
  /** Text typed before picking New measure; empty to suggest a name. */
  initialName: string;
  onCreated: (measureId: string) => void;
  onCancel: (isEscape: boolean) => void;
}) {
  const [definition, setDefinition] = useState<MeasureDefinition>({});
  const [editedName, setEditedName] = useState<string | null>(
    initialName.trim() !== "" ? initialName.trim() : null,
  );
  const [isSaving, setIsSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  // State updates too late to stop a second Enter during the same save.
  const isSavingRef = useRef(false);
  const { create } = useInlineMeasures();

  const name = editedName ?? suggestedName(definition);
  const canAdd = toExpressionId(definition) != null && !isSaving;

  const add = async () => {
    const { table } = definition;
    const expressionId = toExpressionId(definition);
    if (isSavingRef.current || expressionId == null || table == null) {
      return;
    }
    isSavingRef.current = true;
    setIsSaving(true);
    setError(null);
    const measureName = editedName?.trim() || suggestedName(definition);
    const measureId = await create(table, expressionId, measureName).catch(
      () => null,
    );
    isSavingRef.current = false;
    setIsSaving(false);
    if (measureId) {
      onCreated(measureId);
    } else {
      setError(SAVE_ERROR);
    }
  };

  const Body = BODIES[style];

  return (
    <Popover
      opened
      position="bottom-start"
      offset={6}
      shadow="md"
      width={DROPDOWN_WIDTH}
      trapFocus
      returnFocus={false}
      closeOnEscape={false}
      // Always open, so Mantine never calls onClose; a click outside dismisses.
      // A save in flight finishes; leaving now would drop the pill it fills.
      onDismiss={() => !isSavingRef.current && onCancel(false)}
    >
      <Popover.Target>
        <span className={cx(ExplorerS.pill, S.ghost)}>
          {name || "New measure"}
        </span>
      </Popover.Target>
      <Popover.Dropdown
        className={ExplorerS.dropdown}
        p="md"
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            event.preventDefault();
            event.stopPropagation();
            onCancel(true);
          }
        }}
      >
        <Body
          definition={definition}
          onDefinitionChange={(next) => {
            setDefinition(next);
            setError(null);
          }}
          name={name}
          isNameEdited={editedName != null}
          onNameChange={setEditedName}
          canAdd={canAdd}
          isSaving={isSaving}
          error={error}
          onAdd={add}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
