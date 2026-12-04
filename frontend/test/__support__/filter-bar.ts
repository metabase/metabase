import userEvent from "@testing-library/user-event";
import { Editor } from "@tiptap/core";
import type { EditorProps } from "@tiptap/pm/view";

import { act, getConfig, screen } from "__support__/ui";

export const getEditor = () =>
  screen.getByText(
    (_, element) => element?.getAttribute("contenteditable") === "true",
  );

export const getTiptapEditor = () => {
  const element = getEditor();
  return "editor" in element && element.editor instanceof Editor
    ? element.editor
    : null;
};

export const typeText = (text: string) =>
  // workaround for timer-scheduled events (Mantime popover showing its dropdown)
  // causing test discrepancies between jest runners
  getConfig().asyncWrapper(async () =>
    getConfig().eventWrapper(() => {
      const editor = getTiptapEditor();
      if (!editor) {
        return;
      }
      const { view } = editor;
      const { from, to } = view.state.selection;
      const isHandled = view.someProp(
        "handleTextInput",
        (handle: NonNullable<EditorProps["handleTextInput"]>) =>
          handle(view, from, to, text, () => view.state.tr),
      );
      if (!isHandled) {
        view.dispatch(view.state.tr.insertText(text, from, to));
      }
    }),
  );

export const focusBar = () => userEvent.click(getEditor());

export const getPillTexts = () =>
  screen.queryAllByTestId("filter-pill").map((pill) => pill.textContent);

export const editPill = async (index: number) => {
  act(() => {
    const editor = getTiptapEditor();
    const positions: number[] = [];
    editor?.state.doc.descendants((node, pos) => {
      if (node.type.name === "pill") {
        positions.push(pos);
      }
    });
    const pos = positions[index];
    if (editor && pos !== undefined) {
      editor.view.focus();
      editor.commands.setNodeSelection(pos);
    }
  });
  await userEvent.keyboard("{ArrowDown}");
};
