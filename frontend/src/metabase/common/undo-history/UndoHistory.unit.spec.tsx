import userEvent from "@testing-library/user-event";

import { act, render, screen, waitFor } from "__support__/ui";

import {
  UndoHistoryProvider,
  useUndoHistoryExtension,
} from "./UndoHistoryContext";
import {
  UNDO_HISTORY_PASSTHROUGH_PROPS,
  UndoHistoryShortcuts,
} from "./UndoHistoryShortcuts";
import type { UndoHistoryExtensions } from "./history";

type SetupOpts = {
  canUndo?: boolean;
  canRedo?: boolean;
  undoExtensions?: UndoHistoryExtensions | null;
  withExtension?: boolean;
};

function TestExtension({
  onApplyState,
}: {
  onApplyState: (state: unknown) => void;
}) {
  const { recordState } = useUndoHistoryExtension("bar", onApplyState);
  return (
    <button onClick={() => recordState("x or", { coalesceKey: "draft" })}>
      Record
    </button>
  );
}

const setup = ({
  canUndo = true,
  canRedo = true,
  undoExtensions = {},
  withExtension = false,
}: SetupOpts = {}) => {
  const onUndo = jest.fn<Promise<UndoHistoryExtensions | null>, []>(() =>
    Promise.resolve(undoExtensions),
  );
  const onRedo = jest.fn<Promise<UndoHistoryExtensions | null>, []>(() =>
    Promise.resolve({}),
  );
  const onRecordExtensionState = jest.fn();
  const onApplyState = jest.fn<void, [unknown]>();

  render(
    <UndoHistoryProvider
      canUndo={canUndo}
      canRedo={canRedo}
      onUndo={onUndo}
      onRedo={onRedo}
      onRecordExtensionState={onRecordExtensionState}
    >
      <UndoHistoryShortcuts />
      <input aria-label="Text input" />
      <input
        aria-label="Passthrough input"
        {...UNDO_HISTORY_PASSTHROUGH_PROPS}
      />
      <div role="dialog" aria-label="Popover">
        <button>Popover button</button>
      </div>
      <div aria-label="Rich editor" contentEditable tabIndex={0} />
      <div aria-label="Code editor" role="textbox" tabIndex={0} />
      <button>Page button</button>
      {withExtension && <TestExtension onApplyState={onApplyState} />}
    </UndoHistoryProvider>,
  );

  return { onUndo, onRedo, onRecordExtensionState, onApplyState };
};

const pressKeys = (
  target: Element,
  { shiftKey = false }: { shiftKey?: boolean } = {},
) => {
  const event = new KeyboardEvent("keydown", {
    key: "z",
    metaKey: true,
    shiftKey,
    bubbles: true,
    cancelable: true,
  });
  act(() => {
    target.dispatchEvent(event);
  });
  return event;
};

describe("UndoHistoryShortcuts", () => {
  it("undoes with Cmd+Z and Ctrl+Z", async () => {
    const { onUndo, onRedo } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Page button" }));
    await userEvent.keyboard("{Meta>}z{/Meta}");
    await userEvent.keyboard("{Control>}z{/Control}");

    expect(onUndo).toHaveBeenCalledTimes(2);
    expect(onRedo).not.toHaveBeenCalled();
  });

  it("redoes with Cmd+Shift+Z and Ctrl+Y", async () => {
    const { onUndo, onRedo } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Page button" }));
    await userEvent.keyboard("{Meta>}{Shift>}z{/Shift}{/Meta}");
    await userEvent.keyboard("{Control>}y{/Control}");

    expect(onRedo).toHaveBeenCalledTimes(2);
    expect(onUndo).not.toHaveBeenCalled();
  });

  it("leaves Cmd+Z to a focused input with text", async () => {
    const { onUndo } = setup();

    await userEvent.type(screen.getByLabelText("Text input"), "a");
    const undoEvent = pressKeys(screen.getByLabelText("Text input"));

    expect(undoEvent.defaultPrevented).toBe(false);
    expect(onUndo).not.toHaveBeenCalled();
  });

  it("leaves Cmd+Z to a focused empty input", async () => {
    const { onUndo } = setup();

    await userEvent.click(screen.getByLabelText("Text input"));
    const undoEvent = pressKeys(screen.getByLabelText("Text input"));

    expect(undoEvent.defaultPrevented).toBe(false);
    expect(onUndo).not.toHaveBeenCalled();
  });

  it("undoes the page change from an empty passthrough input", async () => {
    const { onUndo } = setup();

    await userEvent.click(screen.getByLabelText("Passthrough input"));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    expect(onUndo).toHaveBeenCalledTimes(1);
  });

  it("leaves Cmd+Z to a passthrough input with text", async () => {
    const { onUndo } = setup();

    await userEvent.type(screen.getByLabelText("Passthrough input"), "a");
    const undoEvent = pressKeys(screen.getByLabelText("Passthrough input"));

    expect(undoEvent.defaultPrevented).toBe(false);
    expect(onUndo).not.toHaveBeenCalled();
  });

  it("ignores Cmd+Z that comes from a dialog", async () => {
    const { onUndo } = setup();

    const popoverButton = screen.getByRole("button", {
      name: "Popover button",
    });
    await userEvent.click(popoverButton);
    const undoEvent = pressKeys(popoverButton);

    expect(undoEvent.defaultPrevented).toBe(false);
    expect(onUndo).not.toHaveBeenCalled();
  });

  it("blocks the browser undo when there is nothing to undo or redo", async () => {
    const { onUndo, onRedo } = setup({ canUndo: false, canRedo: false });

    const pageButton = screen.getByRole("button", { name: "Page button" });
    await userEvent.click(pageButton);
    const undoEvent = pressKeys(pageButton);
    const redoEvent = pressKeys(pageButton, { shiftKey: true });

    expect(undoEvent.defaultPrevented).toBe(true);
    expect(redoEvent.defaultPrevented).toBe(true);
    expect(onUndo).not.toHaveBeenCalled();
    expect(onRedo).not.toHaveBeenCalled();
  });

  it("leaves Cmd+Z to a focused content-editable element", async () => {
    const { onUndo } = setup();

    await userEvent.click(screen.getByLabelText("Rich editor"));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    expect(onUndo).not.toHaveBeenCalled();
  });

  it("leaves Cmd+Z to a focused element with the textbox role", async () => {
    const { onUndo } = setup();

    await userEvent.click(screen.getByLabelText("Code editor"));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    expect(onUndo).not.toHaveBeenCalled();
  });

  it("does nothing while a modal is open", async () => {
    const { onUndo } = setup();
    const modal = document.createElement("div");
    modal.setAttribute("aria-modal", "true");
    document.body.append(modal);

    const pageButton = screen.getByRole("button", { name: "Page button" });
    await userEvent.click(pageButton);
    const undoEvent = pressKeys(pageButton);

    expect(undoEvent.defaultPrevented).toBe(false);
    expect(onUndo).not.toHaveBeenCalled();
    modal.remove();
  });
});

describe("useUndoHistoryExtension", () => {
  it("gives the extension its state of the restored step", async () => {
    const { onApplyState } = setup({
      withExtension: true,
      undoExtensions: { bar: "x or" },
    });

    await userEvent.click(screen.getByRole("button", { name: "Page button" }));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    await waitFor(() => expect(onApplyState).toHaveBeenCalledWith("x or"));
    expect(onApplyState).toHaveBeenCalledTimes(1);
  });

  it("gives the extension undefined when the restored step has no state for it", async () => {
    const { onApplyState } = setup({ withExtension: true, undoExtensions: {} });

    await userEvent.click(screen.getByRole("button", { name: "Page button" }));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    await waitFor(() => expect(onApplyState).toHaveBeenCalledWith(undefined));
  });

  it("does not change the extension when nothing was restored", async () => {
    const { onUndo, onApplyState } = setup({
      withExtension: true,
      undoExtensions: null,
    });

    await userEvent.click(screen.getByRole("button", { name: "Page button" }));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    await waitFor(() => expect(onUndo).toHaveBeenCalled());
    expect(onApplyState).not.toHaveBeenCalled();
  });

  it("records the extension state under the extension's name", async () => {
    const { onRecordExtensionState } = setup({ withExtension: true });

    await userEvent.click(screen.getByRole("button", { name: "Record" }));

    expect(onRecordExtensionState).toHaveBeenCalledTimes(1);
    expect(onRecordExtensionState).toHaveBeenCalledWith({
      extensions: { bar: "x or" },
      source: "bar",
      coalesceKey: "draft",
    });
  });
});
