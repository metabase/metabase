import { Editor } from "@tiptap/core";
import { DecorationSet } from "@tiptap/pm/view";

import { OR, createTestExtensions, pill } from "../../test-utils";
import { tokensToContent } from "../document";

import { hasSelectionDecoration } from "./selection-highlight";

// A at 0, OR at 1, B at 2
const setup = () =>
  new Editor({
    extensions: createTestExtensions(),
    content: tokensToContent([[pill("A"), OR, pill("B")]]),
  });

const getSelectedPositions = (editor: Editor) =>
  editor.state.plugins
    .flatMap((plugin) => {
      const decorations = plugin.props.decorations?.call(plugin, editor.state);
      return decorations instanceof DecorationSet ? decorations.find() : [];
    })
    .filter((decoration) => hasSelectionDecoration([decoration]))
    .map(({ from }) => from);

describe("selection highlight", () => {
  it("marks a clicked pill", () => {
    const editor = setup();
    editor.commands.setNodeSelection(2);
    expect(getSelectedPositions(editor)).toEqual([2]);
  });

  it.each([
    { from: 0, to: 3, positions: [0, 1, 2] },
    { from: 1, to: 3, positions: [1, 2] },
    { from: 1, to: 1, positions: [] },
  ])(
    "marks $positions for a text selection from $from to $to",
    ({ from, to, positions }) => {
      const editor = setup();
      editor.commands.setTextSelection({ from, to });
      expect(getSelectedPositions(editor)).toEqual(positions);
    },
  );
});
