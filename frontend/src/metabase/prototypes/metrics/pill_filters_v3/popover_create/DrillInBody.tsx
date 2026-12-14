import { useRef, useState } from "react";

import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";

import type { BarItem } from "../../explorer_v3/TokenBar";
import { TABLE_ITEMS } from "../inlineCreate";

import S from "./MeasurePopover.module.css";
import { PickList } from "./PickList";
import {
  FUNCTION_ITEMS,
  type MeasureBodyProps,
  type MeasureDefinition,
  columnItems,
  needsColumn,
} from "./measureDefinition";

type Pane = "table" | "function" | "column";

const PLACEHOLDERS: Record<Pane, string> = {
  table: "Search tables",
  function: "Search functions",
  column: "Search columns",
};

function paneOf(definition: MeasureDefinition): Pane {
  if (definition.table == null) {
    return "table";
  }
  // Count needs no column: it stays on Functions while it saves.
  return needsColumn(definition) ? "column" : "function";
}

/** One step back: the column pane drops the function, the function pane the table. */
function stepBack(definition: MeasureDefinition): MeasureDefinition {
  return paneOf(definition) === "column" ? { table: definition.table } : {};
}

function paneItems(pane: Pane, { table = "", fn = "" }: MeasureDefinition) {
  switch (pane) {
    case "table":
      return TABLE_ITEMS;
    case "function":
      return FUNCTION_ITEMS;
    case "column":
      return columnItems(fn, table);
  }
}

/**
 * Popover steps: one pane at a time, tables, then functions, then columns. The
 * header is the measure's name; picking the last part adds the measure.
 */
export function DrillInBody({
  definition,
  onDefinitionChange,
  name,
  isNameEdited,
  onNameChange,
  isSaving,
  error,
  onAdd,
}: MeasureBodyProps) {
  const pane = paneOf(definition);
  const searchRef = useRef<HTMLInputElement>(null);
  const { table, fn } = definition;

  const items = paneItems(pane, definition);

  const pick = (item: BarItem) => {
    if (isSaving) {
      return;
    }
    if (pane === "table") {
      onDefinitionChange({ table: item.id });
    } else if (pane === "function") {
      const next = { table, fn: item.id };
      if (needsColumn(next)) {
        onDefinitionChange(next);
      } else {
        onAdd(next);
      }
    } else {
      onAdd({ table, fn, column: item.id });
    }
  };

  return (
    <Stack gap="xs">
      <Group className={S.header} gap="xs" wrap="nowrap">
        {pane !== "table" && (
          <ActionIcon
            variant="subtle"
            size="sm"
            c="text-secondary"
            aria-label="Back"
            onClick={() => onDefinitionChange(stepBack(definition))}
          >
            <Icon name="chevronleft" size={12} />
          </ActionIcon>
        )}
        <NameTitle
          name={name}
          isNameEdited={isNameEdited}
          onNameChange={onNameChange}
          onDone={() => searchRef.current?.focus()}
        />
        {isSaving ? (
          <Loader size="xs" />
        ) : (
          table && (
            <Text size="sm" c="text-secondary">
              {table}
            </Text>
          )
        )}
      </Group>
      <Box style={isSaving ? { pointerEvents: "none" } : undefined}>
        <PickList
          key={pane}
          inputRef={searchRef}
          items={items}
          placeholder={PLACEHOLDERS[pane]}
          onPick={pick}
          onBackspaceEmpty={
            pane === "table"
              ? undefined
              : () => onDefinitionChange(stepBack(definition))
          }
        />
      </Box>
      {error && (
        <Text size="sm" c="feedback-negative">
          {error}
        </Text>
      )}
    </Stack>
  );
}

/**
 * The name as a title; click it, or Enter on it, to type another. Typing
 * renames at once, so a pick right after still gets the new name. Escape
 * puts the old name back.
 */
function NameTitle({
  name,
  isNameEdited,
  onNameChange,
  onDone,
}: Pick<MeasureBodyProps, "name" | "isNameEdited" | "onNameChange"> & {
  onDone: () => void;
}) {
  const [before, setBefore] = useState<{
    name: string;
    isEdited: boolean;
  } | null>(null);

  if (before != null) {
    const end = () => {
      if (name.trim() === "") {
        onNameChange(null);
      }
      setBefore(null);
    };
    return (
      <input
        className={S.titleInput}
        aria-label="Name"
        value={name}
        autoFocus
        onFocus={(event) => event.currentTarget.select()}
        onChange={(event) => onNameChange(event.target.value)}
        onBlur={end}
        onKeyDown={(event) => {
          if (event.key === "Enter") {
            event.preventDefault();
            end();
            onDone();
          } else if (event.key === "Escape") {
            // Leaves renaming, not the whole popover.
            event.stopPropagation();
            onNameChange(before.isEdited ? before.name : null);
            setBefore(null);
            onDone();
          }
        }}
      />
    );
  }
  return (
    <UnstyledButton
      className={S.title}
      onClick={() => setBefore({ name, isEdited: isNameEdited })}
    >
      <Text
        fw={700}
        size="lg"
        c={isNameEdited ? "text-primary" : "text-secondary"}
        truncate
      >
        {name || "New measure"}
      </Text>
    </UnstyledButton>
  );
}
