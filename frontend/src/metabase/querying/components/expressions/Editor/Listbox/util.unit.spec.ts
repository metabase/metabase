import {
  type CompletionContext,
  autocompletion,
  completionStatus,
  moveCompletionSelection,
  selectedCompletionIndex,
  startCompletion,
} from "@codemirror/autocomplete";
import { EditorState } from "@codemirror/state";
import { EditorView } from "@codemirror/view";

import { act, renderHook, waitFor } from "__support__/ui";

import { useCompletions } from "./util";

describe("useCompletions", () => {
  it("should follow the selection while a slower source is still loading", async () => {
    const answeredSource = (context: CompletionContext) => ({
      from: context.pos,
      options: [{ label: "Location" }, { label: "Longitude" }],
    });
    const loadingSource = () => new Promise<null>(() => undefined);
    const view = new EditorView({
      state: EditorState.create({
        extensions: [
          autocompletion({
            override: [answeredSource, loadingSource],
            interactionDelay: 0,
          }),
        ],
      }),
      parent: document.body,
    });
    try {
      act(() => {
        startCompletion(view);
      });
      // CodeMirror shows the options of the sources that answered after a short wait
      await waitFor(() => expect(selectedCompletionIndex(view.state)).toBe(0));
      expect(completionStatus(view.state)).toBe("pending");

      const { result, rerender } = renderHook(
        ({ state }) => useCompletions(state),
        { initialProps: { state: view.state } },
      );
      expect(result.current.selectedOption).toBe(0);
      for (const [isForward, index] of [
        [true, 1],
        [false, 0],
      ] as const) {
        expect(moveCompletionSelection(isForward)(view)).toBe(true);
        expect(selectedCompletionIndex(view.state)).toBe(index);
        rerender({ state: view.state });
        expect(result.current.selectedOption).toBe(index);
      }
    } finally {
      view.destroy();
    }
  });
});
