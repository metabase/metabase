import {
  type Extension,
  Prec,
  StateEffect,
  StateField,
} from "@codemirror/state";
import {
  Decoration,
  type DecorationSet,
  EditorView,
  WidgetType,
  keymap,
  placeholder,
} from "@codemirror/view";
import { useMemo } from "react";

import S from "./FormulaDraftEditor.module.css";

class EqualsSignWidget extends WidgetType {
  toDOM() {
    const element = document.createElement("span");
    element.className = S.equalsSign;
    element.textContent = "=";
    element.setAttribute("aria-hidden", "true");
    return element;
  }

  ignoreEvent() {
    return false;
  }
}

const equalsSign = /* #__PURE__ */ EditorView.decorations.of(
  /* #__PURE__ */ Decoration.set(
    /* #__PURE__ */ Decoration.widget({
      widget: /* #__PURE__ */ new EqualsSignWidget(),
      side: -1,
    }).range(0),
  ),
);

export type ErrorRange = { from: number; to: number };

export const setErrorRange =
  /* #__PURE__ */ StateEffect.define<ErrorRange | null>();

const errorMark = /* #__PURE__ */ Decoration.mark({ class: S.errorMark });

/** Underlines the range of the error that the last Run found, until the next edit. */
const errorRangeField = /* #__PURE__ */ StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update(value, transaction) {
    if (transaction.docChanged) {
      value = Decoration.none;
    }
    for (const effect of transaction.effects) {
      if (effect.is(setErrorRange)) {
        const range = effect.value;
        value =
          range == null || range.from >= range.to
            ? Decoration.none
            : Decoration.set(errorMark.range(range.from, range.to));
      }
    }
    return value;
  },
  provide: (field) => EditorView.decorations.from(field),
});

export function useInlineEditorExtensions({
  accessibleName,
  placeholderText,
}: {
  accessibleName: string;
  placeholderText: string;
}): Extension[] {
  return useMemo(
    () => [
      equalsSign,
      EditorView.contentAttributes.of({ "aria-label": accessibleName }),
      placeholder(placeholderText),
      errorRangeField,
      Prec.highest(
        keymap.of([
          {
            key: "Mod-Enter",
            // the editor frame runs the formula; this stops CodeMirror from adding a line
            run: () => true,
          },
        ]),
      ),
    ],
    [accessibleName, placeholderText],
  );
}
