import { completionStatus } from "@codemirror/autocomplete";
import type { Extension } from "@codemirror/state";
import { hoverTooltip } from "@codemirror/view";
import { type ReactNode, useMemo, useState } from "react";
import { createPortal } from "react-dom";

import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { HelpText } from "../HelpText";

import S from "./FunctionHover.module.css";
import { getFunctionAtPos, hasReference } from "./utils";

/** Long enough that the reference doesn't show while the pointer passes over the code. */
const HOVER_DELAY_MS = 1150;

type HoverCard = {
  container: HTMLElement;
  name: Lib.DefinedClauseName;
};

/**
 * Shows the reference of a function when the pointer rests on its name, unless the suggestions
 * are open. Returns the editor extension and the portal that renders the reference.
 */
export function useFunctionHover({
  database,
  reportTimezone,
  expressionMode,
}: {
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
  expressionMode: Lib.ExpressionMode;
}): [Extension, ReactNode] {
  const [card, setCard] = useState<HoverCard | null>(null);

  const extension = useMemo(
    () =>
      hoverTooltip(
        (view, pos) => {
          if (completionStatus(view.state) != null) {
            return null;
          }
          const fn = getFunctionAtPos(view.state.doc.toString(), pos);
          if (fn == null || !hasReference(fn.name, database, expressionMode)) {
            return null;
          }
          return {
            pos: fn.from,
            end: fn.to,
            above: false,
            create: () => {
              const container = document.createElement("div");
              setCard({ container, name: fn.name });
              return {
                dom: container,
                destroy: () =>
                  setCard((current) =>
                    current?.container === container ? null : current,
                  ),
              };
            },
          };
        },
        { hoverTime: HOVER_DELAY_MS, hideOnChange: true },
      ),
    [database, expressionMode],
  );

  const portal =
    card != null
      ? createPortal(
          <div className={S.card} data-testid="expression-function-reference">
            <HelpText
              enclosingFunction={{ name: card.name, arg: null }}
              database={database}
              reportTimezone={reportTimezone}
              expressionMode={expressionMode}
            />
          </div>,
          card.container,
        )
      : null;

  return [extension, portal];
}
