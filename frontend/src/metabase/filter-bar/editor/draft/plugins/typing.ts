import { type Editor, Extension, InputRule } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import { PAREN_TEXT } from "../../../model";
import { insertBoolOp } from "../../commands";
import { insertDraftWithText } from "../layout";
import { findDraftAt, getDraftRange, hasParts } from "../read";

const createBoolOpRule = () =>
  new InputRule({
    find: /^(and|or) $/i,
    handler: ({ state, chain, match }) => {
      const draft = findDraftAt(state.selection.$from);
      if (!draft || hasParts(draft.node)) {
        return null;
      }
      const type = match[1].toLowerCase() === "or" ? "or" : "and";
      insertBoolOp({ chain, state, range: getDraftRange(draft) }, type);
    },
  });

const createTyping = (editor: Editor) =>
  new Plugin({
    props: {
      handleTextInput: (view, from, to, text) => {
        if (findDraftAt(view.state.selection.$from)) {
          return false;
        }
        const isParen = Object.values(PAREN_TEXT).includes(text);
        if (isParen) {
          return false;
        }
        if (text.trim() !== "") {
          insertDraftWithText(editor, { from, to }, text);
        }
        return true;
      },
    },
  });

/**
 * Typing outside a Draft starts one. Typing `and ` or `or ` into a Draft with
 * no parts yet turns it into a boolean operator.
 */
export const createDraftTyping = () =>
  Extension.create({
    name: "draftTyping",
    priority: 1100,
    addInputRules: () => [createBoolOpRule()],
    addProseMirrorPlugins() {
      return [createTyping(this.editor)];
    },
  });
