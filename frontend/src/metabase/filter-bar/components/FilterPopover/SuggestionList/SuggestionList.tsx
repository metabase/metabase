import {
  type ReactNode,
  type Ref,
  useEffect,
  useImperativeHandle,
  useState,
} from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";

import { Box, Combobox, useCombobox } from "metabase/ui";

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
  const store = useCombobox();
  const [collapsedKeys, setCollapsedKeys] = useState<ReadonlySet<string>>(
    new Set(),
  );
  const visibleGroups = getVisibleGroups(groups, collapsedKeys, query);
  const options = getOptions(visibleGroups);
  const optionsRef = useLatest(options);

  const selectByKey = (key: string) =>
    store.selectOption(options.findIndex((option) => option.key === key));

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

  const pickSelected = () => {
    const hasSelected = store.getSelectedOptionIndex() >= 0;
    store.clickSelectedOption();
    return hasSelected;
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

  const { selectOption, resetSelectedOption } = store;
  useEffect(() => {
    const firstItemIndex = optionsRef.current.findIndex(
      ({ type }) => type === "item",
    );
    const shouldStartUnselected = query === "" && !selectFirstByDefault;
    if (firstItemIndex < 0 || shouldStartUnselected) {
      resetSelectedOption();
      return;
    }
    selectOption(firstItemIndex);
  }, [
    selectOption,
    resetSelectedOption,
    query,
    groups,
    optionsRef,
    selectFirstByDefault,
  ]);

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
        <SuggestionRows groups={visibleGroups} onHover={selectByKey} />
        {footer && <Box className={S.footer}>{footer}</Box>}
      </Box>
    </Combobox>
  );
};
