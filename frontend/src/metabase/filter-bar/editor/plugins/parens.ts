import { Extension, InputRule, type JSONContent } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";

import { closeToken, openToken } from "../../model";
import { findDraftAt } from "../draft/read";
import { connectorContent } from "../nodes/nodes";
import { isCloseNode, isOpenNode, isPillNode } from "../nodes/types";

const PAREN_OPEN = connectorContent(openToken());
const PAREN_CLOSE = connectorContent(closeToken());

const createParenRule = (
  find: RegExp,
  getContent: (next: PmNode | null) => JSONContent[],
) =>
  new InputRule({
    find,
    handler: ({ state, range, range: { from, to }, chain: getChain }) => {
      if (findDraftAt(state.selection.$from)) {
        return null;
      }
      const content = getContent(state.doc.resolve(to).nodeAfter);

      const chain = getChain().deleteRange(range);
      if (content.length) {
        chain.insertContentAt(from, content);
      }
      chain.setTextSelection(from + 1).run();
    },
  });

export const createParens = () =>
  Extension.create({
    name: "parens",
    priority: 1000,
    addInputRules: () => [
      createParenRule(/\($/, (next) =>
        isPillNode(next) || isOpenNode(next)
          ? [PAREN_OPEN]
          : [PAREN_OPEN, PAREN_CLOSE],
      ),
      createParenRule(/\)$/, (next) =>
        isCloseNode(next) ? [] : [PAREN_CLOSE],
      ),
    ],
  });
