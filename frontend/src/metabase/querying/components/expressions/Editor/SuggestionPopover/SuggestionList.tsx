import {
  acceptCompletion,
  setSelectedCompletion,
} from "@codemirror/autocomplete";
import type { EditorState } from "@codemirror/state";
import type { EditorView } from "@codemirror/view";
import { Fragment, useCallback } from "react";

import {
  type FunctionSummaryOptions,
  getSectionName,
} from "metabase/querying/expressions";
import { DelayGroup, ScrollArea } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { useCompletions } from "../Listbox";

import { SuggestionItem } from "./SuggestionItem";
import S from "./SuggestionList.module.css";

export function SuggestionList({
  state,
  view,
  query,
  stageIndex,
  heading,
  database,
  reportTimezone,
}: {
  state: EditorState;
  view: EditorView;
  query: Lib.Query;
  stageIndex: number;
  /** Shown above the options, like the description of the current argument. */
  heading?: string;
} & FunctionSummaryOptions) {
  const { options, selectedOption } = useCompletions(state);

  const handleOptionClick = useCallback(
    (index: number) => {
      view.dispatch({ effects: [setSelectedCompletion(index)] });
      acceptCompletion(view);
    },
    [view],
  );

  return (
    <>
      {heading != null && <div className={S.heading}>{heading}</div>}
      <ScrollArea
        className={S.scrollArea}
        classNames={{ viewport: S.viewport }}
        type="auto"
        scrollbars="y"
      >
        <ul role="listbox" className={S.listbox}>
          <DelayGroup>
            {options.map((option, index) => {
              const previous = options[index - 1];
              const isNewSection =
                previous != null &&
                getSectionName(option) !== getSectionName(previous);
              return (
                <Fragment key={option.displayLabel ?? option.label}>
                  {isNewSection && (
                    <li role="presentation" className={S.divider} />
                  )}
                  {option.heading != null && (
                    <li role="presentation" className={S.section}>
                      {option.heading}
                    </li>
                  )}
                  <SuggestionItem
                    option={option}
                    index={index}
                    isSelected={selectedOption === index}
                    query={query}
                    stageIndex={stageIndex}
                    database={database}
                    reportTimezone={reportTimezone}
                    onClick={handleOptionClick}
                  />
                </Fragment>
              );
            })}
          </DelayGroup>
        </ul>
      </ScrollArea>
    </>
  );
}
