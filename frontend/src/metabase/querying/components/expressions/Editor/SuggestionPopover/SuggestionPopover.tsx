import type { EditorState } from "@codemirror/state";
import type { EditorView } from "@codemirror/view";
import cx from "classnames";
import { type RefObject, useMemo } from "react";

import {
  type FunctionSummaryOptions,
  enclosingFunction,
} from "metabase/querying/expressions";
import { Box, Popover } from "metabase/ui";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";

import { useCompletions } from "../Listbox";

import { SuggestionList } from "./SuggestionList";
import S from "./SuggestionPopover.module.css";
import { getArgumentDescription } from "./utils";

export function SuggestionPopover({
  query,
  stageIndex,
  database,
  reportTimezone,
  tooltipRef,
  state,
  view,
}: {
  query: Lib.Query;
  stageIndex: number;
  tooltipRef: RefObject<HTMLDivElement | null>;
  state: EditorState;
  view: EditorView;
} & FunctionSummaryOptions) {
  const doc = state.doc.toString();
  const head = state.selection.main.head;
  const enclosingFn = useMemo(() => enclosingFunction(doc, head), [doc, head]);

  const { options } = useCompletions(state);
  const hasOptions = options.length > 0;
  const hasFunctions = options.some((option) => !isEmpty(option.clauseName));

  return (
    <Popover
      opened={hasOptions}
      position="bottom-start"
      returnFocus
      closeOnEscape
      middlewares={{ shift: true, flip: false, size: true }}
      floatingStrategy="fixed"
      positionDependencies={[doc, enclosingFn, head]}
    >
      <Popover.Target>
        <Box w={2} h={2} />
      </Popover.Target>
      <Popover.Dropdown
        data-testid="custom-expression-editor-suggestions"
        className={cx(S.dropdown, { [S.narrow]: !hasFunctions })}
        data-ignore-editor-clicks="true"
      >
        <Box className={S.tooltip} ref={tooltipRef}>
          {hasOptions && (
            <SuggestionList
              state={state}
              view={view}
              query={query}
              stageIndex={stageIndex}
              database={database}
              reportTimezone={reportTimezone}
              heading={getArgumentDescription(enclosingFn)}
            />
          )}
        </Box>
      </Popover.Dropdown>
    </Popover>
  );
}
