import cx from "classnames";
import { useRef, useState } from "react";

import { useIsV5 } from "metabase/common/metrics/definition-prototype";
import {
  Box,
  Button,
  Group,
  Icon,
  Input,
  Modal,
  PillsInput,
  Popover,
  Stack,
  TextInput,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import F from "../pill_filters_v3/AddFilterPopover.module.css";

import M from "./CreateModal.module.css";
import { CreateModalTitle } from "./CreateModalTitle";
import S from "./Explorer.module.css";
import {
  type BarItem,
  DRAFT_PREFIX,
  SuggestionList,
  TokenBar,
  matchesItem,
} from "./TokenBar";
import { fakeConditions } from "./fakeAi";
import { type WhereToken, newKey } from "./formula";
import type { Segment } from "./segments";

const LOGIC = ["and", "or", "(", ")"];
const LOGIC_PREFIX = "logic:";
const LOGIC_ITEMS: BarItem[] = LOGIC.map((key) => ({
  id: `${LOGIC_PREFIX}${key}`,
  label: key.toUpperCase(),
  aliases: [key],
  section: "Logic",
  sectionIcon: "calculator",
}));

const isLogic = (token: WhereToken) => LOGIC.includes(token.filter);
const endsCondition = (token: WhereToken | undefined) =>
  token != null && (!isLogic(token) || token.filter === ")");

/**
 * The quick New segment flow from a pill: a name and its filter conditions.
 * Saving adds it to the table's segments and applies it to the pill.
 */
export function NewSegmentModal({
  initialName,
  table,
  getItems,
  onClose,
  onSave,
}: {
  initialName: string;
  table: string;
  getItems: (query: string, exclude: string[]) => BarItem[];
  onClose: () => void;
  onSave: (segment: Segment) => void;
}) {
  const isV5 = useIsV5();
  const [typedName, setName] = useState(initialName);
  /** V5: until it's typed in, the name follows the conditions. */
  const [isNameTyped, setIsNameTyped] = useState(!isV5 || initialName !== "");
  const [conditions, setConditions] = useState<WhereToken[]>([]);
  const inputRef = useRef<HTMLInputElement>(null);
  const filters = conditions.filter((token) => !isLogic(token));
  const autoName = conditions
    .map(({ filter }) => filter)
    .join(" ")
    .replaceAll("( ", "(")
    .replaceAll(" )", ")");
  const name = isNameTyped ? typedName : autoName;
  const canSave = name.trim() !== "" && filters.length > 0;

  /** Inserts at the caret; a condition right after another gets an And between. */
  const insert = (filter: string, caret: number) => {
    const needsAnd =
      (!LOGIC.includes(filter) || filter === "(") &&
      endsCondition(conditions[caret - 1]);
    const added = [
      ...(needsAnd ? [{ key: newKey(), filter: "and" }] : []),
      { key: newKey(), filter },
    ];
    setConditions(conditions.toSpliced(caret, 0, ...added));
    return caret + added.length;
  };
  const toggleLogic = (key: string) =>
    setConditions(
      conditions.map((token) =>
        token.key === key
          ? { ...token, filter: token.filter === "and" ? "or" : "and" }
          : token,
      ),
    );

  const handleSave = () =>
    onSave({
      id: `segment:new-${newKey()}`,
      name: name.trim(),
      table,
      conditions: filters.map(({ filter }) => filter),
    });

  /** Prototype: fake AI, one condition per column the request names. */
  const askAi = (prompt: string, caret: number) => {
    const found = fakeConditions(prompt, (query) =>
      getItems(
        query,
        filters.map(({ filter }) => filter),
      ),
    );
    const added = found.flatMap((filter, index) => [
      ...(index > 0 || endsCondition(conditions[caret - 1])
        ? [{ key: newKey(), filter: "and" }]
        : []),
      { key: newKey(), filter },
    ]);
    setConditions(conditions.toSpliced(caret, 0, ...added));
    return caret + added.length;
  };

  const conditionsBar = (
    <TokenBar
      tokens={conditions}
      inputRef={inputRef}
      placeholder="Type a condition, like Quantity ≥ 5"
      title="Filter by"
      isConnector={isLogic}
      onKeyChar={(char, caret) =>
        char === "(" || char === ")" ? insert(char, caret) : null
      }
      renderToken={(token, { isSelected }) =>
        isLogic(token) ? (
          <button
            className={cx(S.connector, { [S.selected]: isSelected })}
            onClick={() =>
              token.filter === "and" || token.filter === "or"
                ? toggleLogic(token.key)
                : setConditions(
                    conditions.filter(({ key }) => key !== token.key),
                  )
            }
          >
            {token.filter.toUpperCase()}
          </button>
        ) : (
          <span className={cx(S.pill, { [S.selected]: isSelected })}>
            <span className={cx(S.seg, S.segFilter)}>{token.filter}</span>
            <Icon
              name="close"
              size={12}
              className={S.removeIcon}
              aria-label="Remove"
              onMouseDown={(event) => event.preventDefault()}
              onClick={() =>
                setConditions(conditions.filter(({ key }) => key !== token.key))
              }
            />
          </span>
        )
      }
      getItems={(query) => [
        ...getItems(
          query,
          filters.map(({ filter }) => filter),
        ),
        ...LOGIC_ITEMS.filter((item) => matchesItem(item, query)),
      ]}
      onPick={(item, caret) =>
        insert(
          item.id.startsWith(LOGIC_PREFIX)
            ? item.id.slice(LOGIC_PREFIX.length)
            : item.id,
          caret,
        )
      }
      onOpenToken={(index) => toggleLogic(conditions[index].key)}
      ai={
        isV5
          ? {
              placeholder: "Describe the conditions",
              loadingText: "Creating conditions with AI…",
              onAsk: askAi,
            }
          : undefined
      }
      onDelete={(index) => {
        setConditions(conditions.toSpliced(index, 1));
        return index;
      }}
    />
  );

  const nameInput = (
    <TextInput
      label="Name"
      size="md"
      classNames={{ input: M.field }}
      placeholder="Like Weekdays or Lunch hours"
      value={name}
      data-autofocus={(!isV5 && initialName === "") || undefined}
      onChange={(event) => {
        setIsNameTyped(true);
        setName(event.target.value);
      }}
    />
  );

  return (
    <Modal
      opened
      title={
        <CreateModalTitle icon="segment" title="New segment" table={table} />
      }
      onClose={onClose}
      size="lg"
      density="relaxed"
    >
      <Stack gap="xl">
        {!isV5 && nameInput}
        {isV5 ? (
          <Input.Wrapper label="Conditions" size="md">
            <Group
              className={S.explorerBox}
              gap={0}
              wrap="nowrap"
              align="flex-start"
            >
              <Box flex={1} miw={0}>
                {conditionsBar}
              </Box>
              <AddConditionButton
                getItems={(query) =>
                  getItems(
                    query,
                    filters.map(({ filter }) => filter),
                  )
                }
                onPick={(filter) => insert(filter, conditions.length)}
              />
            </Group>
          </Input.Wrapper>
        ) : (
          <PillsInput
            label="Conditions"
            size="md"
            className={S.inputBar}
            classNames={{ input: M.fieldMulti }}
            onClick={() => inputRef.current?.focus()}
          >
            {conditionsBar}
          </PillsInput>
        )}
        {isV5 && nameInput}
      </Stack>
      <Modal.Footer>
        <Button onClick={onClose}>Cancel</Button>
        <Button variant="filled" disabled={!canSave} onClick={handleSave}>
          Save and apply
        </Button>
      </Modal.Footer>
    </Modal>
  );
}

/** V5: the filter button on the right of the bar, like the definition's. */
function AddConditionButton({
  getItems,
  onPick,
}: {
  getItems: (query: string) => BarItem[];
  onPick: (filter: string) => void;
}) {
  const [opened, setOpened] = useState(false);
  const [query, setQuery] = useState("");
  const close = () => {
    setOpened(false);
    setQuery("");
  };
  return (
    <Popover
      opened={opened}
      onChange={(next) => (next ? setOpened(true) : close())}
      position="bottom-end"
      shadow="md"
    >
      <Popover.Target>
        <Tooltip label="Add condition" disabled={opened}>
          <UnstyledButton
            className={cx(F.trigger, { [F.active]: opened })}
            aria-label="Add condition"
            onClick={() => (opened ? close() : setOpened(true))}
          >
            <Icon name="filter_plus" />
          </UnstyledButton>
        </Tooltip>
      </Popover.Target>
      <Popover.Dropdown p={0} w={360} className={S.dropdown}>
        <SuggestionList
          title="Filter by"
          items={getItems(query)}
          highlight={-1}
          isSearching={false}
          onHover={() => undefined}
          onPick={(item) => {
            if (item.id.startsWith(DRAFT_PREFIX)) {
              setQuery(item.id.slice(DRAFT_PREFIX.length));
              return;
            }
            onPick(item.id);
            close();
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
