import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import type { ExtensionContext } from "../../extensions";
import { getPillToken } from "../../nodes/nodes";
import { isPillNode } from "../../nodes/types";
import { editPill } from "../actions";
import { placeCaretInField } from "../layout";
import { isDraftStep } from "../types";

export const getClickedField = ({ target }: MouseEvent) => {
  const value =
    target instanceof Element ? target.closest("[data-part=value]") : null;
  const root = value?.closest("[data-node-view-wrapper]");
  if (!value || !root) {
    return null;
  }
  return [...root.querySelectorAll("[data-part=value]")].indexOf(value);
};

const getClickedPart = ({ target }: MouseEvent) => {
  const element = target instanceof Element ? target : null;
  const part = element?.closest("[data-part]")?.getAttribute("data-part");
  return isDraftStep(part) ? part : null;
};

export const createDraftClick = <F>(context: ExtensionContext<F>) =>
  Extension.create({
    name: "draftClick",
    priority: 1160,
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          // Focusing the bar on press would open the suggestions at the stale
          // caret. Listening after ProseMirror's own listener (plugin views are
          // created later) lets it still track the click.
          view: ({ dom }) => {
            const preventFocus = (event: MouseEvent) => {
              const { target } = event;
              if (target instanceof Element && target.closest(".node-pill")) {
                event.preventDefault();
              }
            };
            dom.addEventListener("mousedown", preventFocus);
            return {
              destroy: () => dom.removeEventListener("mousedown", preventFocus),
            };
          },
          props: {
            handleClickOn: (view, __, node, nodePos, event) => {
              const token = isPillNode(node) ? getPillToken<F>(node) : null;
              const isOpaque = token !== null && token.content.type !== "parts";
              const part = getClickedPart(event);
              const isPartClick = token !== null && part !== null;
              if (!isOpaque && !isPartClick) {
                return false;
              }
              const field = getClickedField(event);
              editPill(context, editor, nodePos, part ?? "value");
              if (field !== null) {
                placeCaretInField(editor, field);
              }
              view.focus();
              return true;
            },
          },
        }),
      ];
    },
  });
