import { useRef, useState } from "react";

import { Group, Icon, Loader, Stack, Text, UnstyledButton } from "metabase/ui";

import {
  type BarItem,
  SuggestionList,
  useSuggestionList,
} from "../../explorer_v3/TokenBar";

import S from "./MeasurePopover.module.css";
import {
  type MeasureBodyProps,
  fieldItems,
  fieldText,
  parseFieldText,
} from "./measureDefinition";

/**
 * Popover B: one expression input with suggestions, like
 * `Sum([Orders.Total])`, and the name on a quiet line under it. Enter adds.
 */
export function FieldBody({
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
  const [text, setText] = useState(() => fieldText(definition));
  const inputRef = useRef<HTMLInputElement>(null);
  const items = fieldItems(text);
  const list = useSuggestionList(items, text);

  const change = (next: string) => {
    setText(next);
    onDefinitionChange(parseFieldText(next));
  };
  const pick = (item: BarItem) => {
    change(item.id);
    inputRef.current?.focus();
  };

  return (
    <Stack gap="sm">
      <input
        ref={inputRef}
        className={S.fieldInput}
        aria-label="Definition"
        placeholder="Sum([Orders.Total])"
        value={text}
        autoFocus
        data-autofocus
        spellCheck={false}
        onChange={(event) => change(event.target.value)}
        onKeyDown={(event) => {
          if (list.handleKeyDown(event, pick)) {
            return;
          }
          if (event.key === "Enter" && canAdd) {
            event.preventDefault();
            onAdd();
          }
        }}
      />
      {items.length > 0 && (
        <div className={S.pickList}>
          <SuggestionList
            items={items}
            highlight={list.highlight}
            isSearching={text.trim() !== ""}
            onHover={list.setHighlight}
            onPick={pick}
          />
        </div>
      )}
      {error && (
        <Text size="sm" c="feedback-negative">
          {error}
        </Text>
      )}
      <Group className={S.nameRow} gap="xs" wrap="nowrap">
        <Text size="sm" c="text-secondary">
          Name
        </Text>
        <NameLine
          name={name}
          isNameEdited={isNameEdited}
          onNameChange={onNameChange}
          onDone={() => inputRef.current?.focus()}
        />
        {isSaving ? (
          <Loader size="xs" />
        ) : (
          canAdd && <span className={S.enterHint}>↵ Add</span>
        )}
      </Group>
    </Stack>
  );
}

/** The name with a pencil; click to type another, Enter or blur keeps it. */
function NameLine({
  name,
  isNameEdited,
  onNameChange,
  onDone,
}: Pick<MeasureBodyProps, "name" | "isNameEdited" | "onNameChange"> & {
  onDone: () => void;
}) {
  const [draft, setDraft] = useState<string | null>(null);

  if (draft != null) {
    const commit = () => {
      // Opening the name without changing it keeps it following the definition.
      if (draft.trim() !== "" && draft.trim() !== name) {
        onNameChange(draft.trim());
      }
      setDraft(null);
      onDone();
    };
    return (
      <input
        className={S.nameLineInput}
        aria-label="Name"
        value={draft}
        autoFocus
        onFocus={(event) => event.currentTarget.select()}
        onChange={(event) => setDraft(event.target.value)}
        onBlur={commit}
        onKeyDown={(event) => {
          if (event.key === "Enter") {
            event.preventDefault();
            commit();
          } else if (event.key === "Escape") {
            // Leaves renaming, not the whole popover.
            event.stopPropagation();
            setDraft(null);
            onDone();
          }
        }}
      />
    );
  }
  return (
    <UnstyledButton
      className={S.nameLine}
      aria-label="Rename"
      onClick={() => setDraft(name)}
    >
      <Text
        size="sm"
        fw={700}
        c={isNameEdited ? "text-primary" : "text-secondary"}
        truncate
      >
        {name || "—"}
      </Text>
      <Icon name="pencil" size={12} c="text-secondary" />
    </UnstyledButton>
  );
}
