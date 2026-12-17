import {
  type ReactNode,
  type Ref,
  useEffect,
  useImperativeHandle,
  useState,
} from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";

import { Box, Combobox, useVirtualizedCombobox } from "metabase/ui";

import type { KeyHandler } from "../../../types";

import S from "./SuggestionList.module.css";
import { SuggestionRows } from "./SuggestionRows/SuggestionRows";
import type { SuggestionGroup } from "./types";
import { getOptions, getVisibleGroups } from "./utils";

type SuggestionListProps<T> = {
  groups: readonly SuggestionGroup<T>[];
  query: string;
  exact: T | null;
  keys: Ref<KeyHandler>;
  footer?: ReactNode;
  selectFirstByDefault?: boolean;
  onPick: (value: T) => void;
};

export const SuggestionList = <T,>({
  groups,
  query,
  exact,
  keys,
  footer,
  selectFirstByDefault = true,
  onPick,
}: SuggestionListProps<T>) => {
  const [collapsedKeys, setCollapsedKeys] = useState<ReadonlySet<string>>(
    new Set(),
  );
  const [selectedKey, setSelectedKey] = useState<string | null>(null);
  const visibleGroups = getVisibleGroups(groups, collapsedKeys, query);
  const options = getOptions(visibleGroups);
  const optionsRef = useLatest(options);
  const selectedIndex = options.findIndex(
    (option) => option.key === selectedKey,
  );

  const toggle = (key: string) => {
    const next = new Set(collapsedKeys);
    if (!next.delete(key)) {
      next.add(key);
    }
    setCollapsedKeys(next);
  };

  const submit = (key: string) => {
    const option = options.find((option) => option.key === key);
    if (option?.type === "header") {
      toggle(option.key);
    }
    if (option?.type === "item") {
      onPick(option.value);
    }
  };

  const store = useVirtualizedCombobox({
    totalOptionsCount: options.length,
    getOptionId: (index) => options[index]?.key ?? null,
    selectedOptionIndex: selectedIndex,
    setSelectedOptionIndex: (index) =>
      setSelectedKey(options[index]?.key ?? null),
    onSelectedOptionSubmit: (index) => submit(options[index].key),
  });

  const pickSelected = () => {
    if (selectedIndex < 0) {
      return false;
    }
    store.clickSelectedOption();
    return true;
  };

  const pickExact = () => {
    if (exact === null) {
      return false;
    }
    onPick(exact);
    return true;
  };

  const move = (select: () => unknown) => {
    select();
    return true;
  };

  useEffect(() => {
    const shouldStartUnselected = query === "" && !selectFirstByDefault;
    if (shouldStartUnselected) {
      setSelectedKey(null);
      return;
    }
    const firstItem = optionsRef.current.find(({ type }) => type === "item");
    setSelectedKey(firstItem?.key ?? null);
  }, [query, groups, optionsRef, selectFirstByDefault]);

  useImperativeHandle(
    keys,
    () => (event: KeyboardEvent) =>
      match(event.key)
        .with("ArrowDown", () => move(store.selectNextOption))
        .with("ArrowUp", () => move(store.selectPreviousOption))
        .with("Enter", pickSelected)
        .with("Tab", () => !event.shiftKey && pickSelected())
        .with(" ", pickExact)
        .otherwise(() => false),
  );

  return (
    <Combobox store={store} onOptionSubmit={submit}>
      <Box
        className={S.list}
        w="20rem"
        mah="27.5rem"
        onMouseDownCapture={(event) => event.preventDefault()}
      >
        <SuggestionRows
          groups={visibleGroups}
          selectedKey={selectedKey}
          onHover={setSelectedKey}
        />
        {footer && <Box className={S.footer}>{footer}</Box>}
      </Box>
    </Combobox>
  );
};
