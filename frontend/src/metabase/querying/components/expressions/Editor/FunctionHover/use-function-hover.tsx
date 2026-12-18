import { completionStatus } from "@codemirror/autocomplete";
import type { Extension } from "@codemirror/state";
import { hoverTooltip } from "@codemirror/view";
import { type ReactNode, useMemo, useState } from "react";
import { createPortal } from "react-dom";

import type { FunctionSummaryOptions } from "metabase/querying/expressions";
import { Box } from "metabase/ui";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";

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
 * Returns the editor extension and the portal of the card. No card shows while the suggestions
 * are open.
 */
export function useFunctionHover({
  database,
  reportTimezone,
  expressionMode,
}: FunctionSummaryOptions & {
  expressionMode: Lib.ExpressionMode;
}): [Extension, ReactNode] {
  const [card, setCard] = useState<HoverCard | null>(null);

  const extension = useMemo(
    () =>
      hoverTooltip(
        (view, pos) => {
          if (!isEmpty(completionStatus(view.state))) {
            return null;
          }
          const fn = getFunctionAtPos(view.state.doc.toString(), pos);
          if (isEmpty(fn) || !hasReference(fn.name, database, expressionMode)) {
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

  const portal = !isEmpty(card)
    ? createPortal(
        <Box
          className={S.card}
          w="25rem"
          mah="31.25rem"
          fz="md"
          data-testid="expression-function-reference"
        >
          <HelpText
            enclosingFunction={{ name: card.name, arg: null }}
            database={database}
            reportTimezone={reportTimezone}
            expressionMode={expressionMode}
          />
        </Box>,
        card.container,
      )
    : null;

  return [extension, portal];
}
