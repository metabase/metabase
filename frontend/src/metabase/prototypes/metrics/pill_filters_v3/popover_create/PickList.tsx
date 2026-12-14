import { type Ref, useState } from "react";

import {
  type BarItem,
  SuggestionList,
  useSuggestionList,
} from "../../explorer_v3/TokenBar";
import { search } from "../../explorer_v3/formula";

import S from "./MeasurePopover.module.css";

/** A search input over a list in the bar's suggestion style: type, arrows, Enter. */
export function PickList({
  items,
  placeholder,
  onPick,
  onBackspaceEmpty,
  inputRef,
}: {
  inputRef?: Ref<HTMLInputElement>;
  items: BarItem[];
  placeholder: string;
  onPick: (item: BarItem) => void;
  onBackspaceEmpty?: () => void;
}) {
  const [query, setQuery] = useState("");
  const matches = search(items, query);
  const list = useSuggestionList(matches, query);

  return (
    <div>
      <input
        ref={inputRef}
        className={S.search}
        value={query}
        placeholder={placeholder}
        aria-label={placeholder}
        autoFocus
        data-autofocus
        onChange={(event) => setQuery(event.target.value)}
        onKeyDown={(event) => {
          if (list.handleKeyDown(event, onPick)) {
            return;
          }
          if (event.key === "Backspace" && query === "" && onBackspaceEmpty) {
            event.preventDefault();
            onBackspaceEmpty();
          }
        }}
      />
      <div className={S.pickList}>
        <SuggestionList
          items={matches}
          highlight={list.highlight}
          isSearching={query.trim() !== ""}
          onHover={list.setHighlight}
          onPick={onPick}
        />
      </div>
    </div>
  );
}
