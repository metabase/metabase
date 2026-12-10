import type { EditorState } from "@codemirror/state";
import type { EditorView } from "@codemirror/view";
import cx from "classnames";
import { type RefObject, useMemo } from "react";

import { enclosingFunction } from "metabase/querying/expressions";
import { Popover } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { useCompletions } from "../Listbox";

import { SuggestionList } from "./SuggestionList";
import S from "./SuggestionPopover.module.css";
import { getArgumentDescription } from "./utils";

/**
 * The suggestions of an editor with code assistance: functions with a short description, then
 * the columns with their table. Above them, the description of the argument at the cursor.
 */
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
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;

  // from tooltip extension
  tooltipRef: RefObject<HTMLDivElement | null>;
  state: EditorState;
  view: EditorView;
}) {
  const doc = state.doc.toString();
  const head = state.selection.main.head;
  const enclosingFn = useMemo(() => enclosingFunction(doc, head), [doc, head]);

  const { options } = useCompletions(state);
  const hasOptions = options.length > 0;
  const hasFunctions = options.some((option) => option.clauseName != null);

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
        <div className={S.target} />
      </Popover.Target>
      <Popover.Dropdown
        data-testid="custom-expression-editor-suggestions"
        className={cx(S.dropdown, { [S.narrow]: !hasFunctions })}
        data-ignore-editor-clicks="true"
      >
        <div className={S.tooltip} ref={tooltipRef}>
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
        </div>
      </Popover.Dropdown>
    </Popover>
  );
}
