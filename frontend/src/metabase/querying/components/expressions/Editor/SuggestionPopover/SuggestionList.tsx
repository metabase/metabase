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
import { Box, DelayGroup, Flex, ScrollArea } from "metabase/ui";
import { isEmpty } from "metabase/utils/validate";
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
      {!isEmpty(heading) && (
        <Box
          className={S.heading}
          flex="none"
          px="xl"
          py="sm"
          c="text-secondary"
          fz="sm"
          lh="sm"
        >
          {heading}
        </Box>
      )}
      <ScrollArea
        className={S.scrollArea}
        classNames={{ viewport: S.viewport }}
        type="auto"
        scrollbars="y"
      >
        <Flex component="ul" role="listbox" direction="column" gap={1} p="sm">
          <DelayGroup>
            {options.map((option, index) => {
              const previous = options[index - 1];
              const isNewSection =
                !isEmpty(previous) &&
                getSectionName(option) !== getSectionName(previous);
              return (
                <Fragment key={option.displayLabel ?? option.label}>
                  {isNewSection && (
                    <Box
                      component="li"
                      role="presentation"
                      className={S.divider}
                      flex="none"
                      my="sm"
                      mx="-sm"
                    />
                  )}
                  {!isEmpty(option.heading) && (
                    <Flex
                      component="li"
                      role="presentation"
                      flex="none"
                      align="center"
                      h="2rem"
                      px="sm"
                      c="text-secondary"
                      fz="sm"
                      lh="1rem"
                    >
                      {option.heading}
                    </Flex>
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
        </Flex>
      </ScrollArea>
    </>
  );
}
