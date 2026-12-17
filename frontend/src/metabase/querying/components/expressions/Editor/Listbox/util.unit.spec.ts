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

// past CodeMirror's 100 ms wait for slower sources and its 75 ms delay before keys move the selection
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
          autocompletion({ override: [answeredSource, loadingSource] }),
        ],
      }),
      parent: document.body,
    });
    await act(async () => {
      startCompletion(view);
      await sleep(SETTLE_MS);
    });
    expect(completionStatus(view.state)).toBe("pending");

    const { result, rerender } = renderHook(
      ({ state }) => useCompletions(state),
      { initialProps: { state: view.state } },
    );
    for (const isForward of [true, false]) {
      moveCompletionSelection(isForward)(view);
      rerender({ state: view.state });
      expect(result.current.selectedOption).toBe(
        selectedCompletionIndex(view.state),
      );
    }

    view.destroy();
  });
});
