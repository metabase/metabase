import { useRef, useState } from "react";

import {
  ActionIcon,
  Button,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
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
  suggestedName,
  toExpressionId,
} from "./measureDefinition";

type PickPane = "table" | "function" | "column";
type Pane = PickPane | "name";

const PLACEHOLDERS: Record<PickPane, string> = {
  table: "Search tables",
  function: "Search functions",
  column: "Search columns",
};

function paneOf(definition: MeasureDefinition): Pane {
  if (definition.table == null) {
    return "table";
  }
  if (toExpressionId(definition) != null) {
    return "name";
  }
  return needsColumn(definition) ? "column" : "function";
}

/** One step back: drops the last part picked. */
function stepBack({ table, fn, column }: MeasureDefinition): MeasureDefinition {
  if (column != null) {
    return { table, fn };
  }
  return fn != null ? { table } : {};
}

function paneItems(pane: PickPane, { table = "", fn = "" }: MeasureDefinition) {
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
 * Popover steps: one pane at a time, tables, then functions, then columns, then
 * the measure's name. Until that last pane, the header is the name.
 */
export function DrillInBody({
  definition,
  onDefinitionChange,
  name,
  isNameEdited,
  onNameChange,
  canAdd,
  isSaving,
  error,
  onAdd,
}: MeasureBodyProps) {
  const pane = paneOf(definition);
  const searchRef = useRef<HTMLInputElement>(null);
  const { table, fn } = definition;

  const pick = (item: BarItem) => {
    if (pane === "table") {
      onDefinitionChange({ table: item.id });
    } else if (pane === "function") {
      onDefinitionChange({ table, fn: item.id });
    } else {
      onDefinitionChange({ table, fn, column: item.id });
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
            disabled={isSaving}
            onClick={() => onDefinitionChange(stepBack(definition))}
          >
            <Icon name="chevronleft" size={12} />
          </ActionIcon>
        )}
        {pane === "name" ? (
          <Text fw="bold" size="lg" flex={1}>
            Name
          </Text>
        ) : (
          <NameTitle
            name={name}
            isNameEdited={isNameEdited}
            onNameChange={onNameChange}
            onDone={() => searchRef.current?.focus()}
          />
        )}
        {table && (
          <Text size="sm" c="text-secondary">
            {table}
          </Text>
        )}
      </Group>
      {pane === "name" ? (
        <NameStep
          name={name}
          suggestion={suggestedName(definition)}
          canAdd={canAdd}
          isSaving={isSaving}
          onNameChange={onNameChange}
          onAdd={onAdd}
        />
      ) : (
        <PickList
          key={pane}
          inputRef={searchRef}
          items={paneItems(pane, definition)}
          placeholder={PLACEHOLDERS[pane]}
          onPick={pick}
          onBackspaceEmpty={
            pane === "table"
              ? undefined
              : () => onDefinitionChange(stepBack(definition))
          }
        />
      )}
      {error && (
        <Text size="sm" c="feedback-negative">
          {error}
        </Text>
      )}
    </Stack>
  );
}

/** The last step: the suggested name, selected, so typing replaces it. */
function NameStep({
  name,
  suggestion,
  canAdd,
  isSaving,
  onNameChange,
  onAdd,
}: Pick<
  MeasureBodyProps,
  "name" | "canAdd" | "isSaving" | "onNameChange" | "onAdd"
> & {
  /** The name it gets when left empty. */
  suggestion: string;
}) {
  return (
    <Stack gap="sm">
      <TextInput
        aria-label="Name"
        autoComplete="off"
        placeholder={suggestion}
        value={name}
        readOnly={isSaving}
        autoFocus
        onFocus={(event) => event.currentTarget.select()}
        onChange={(event) => onNameChange(event.currentTarget.value)}
        onKeyDown={(event) => {
          if (event.key === "Enter") {
            event.preventDefault();
            onAdd();
          }
        }}
      />
      <Group justify="flex-end">
        <Button
          variant="filled"
          size="sm"
          disabled={!canAdd && !isSaving}
          loading={isSaving}
          onClick={onAdd}
        >
          Add
        </Button>
      </Group>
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
