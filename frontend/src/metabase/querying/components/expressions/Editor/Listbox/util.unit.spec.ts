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

import { act, renderHook } from "__support__/ui";

import { useCompletions } from "./util";

// past CodeMirror's 100 ms wait before it shows the options of the sources that answered
const SETTLE_MS = 250;

function sleep(ms: number) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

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
      await act(async () => {
        startCompletion(view);
        await sleep(SETTLE_MS);
      });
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
