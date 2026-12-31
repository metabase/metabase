import userEvent from "@testing-library/user-event";

import { act, render, screen } from "__support__/ui";

import { UndoHistoryProvider } from "./UndoHistoryContext";
import {
  UNDO_HISTORY_PASSTHROUGH_PROPS,
  UndoHistoryShortcuts,
} from "./UndoHistoryShortcuts";

type SetupOpts = {
  canUndo?: boolean;
  canRedo?: boolean;
};

const setup = ({ canUndo = true, canRedo = true }: SetupOpts = {}) => {
  const onUndo = jest.fn<void, []>();
  const onRedo = jest.fn<void, []>();

  render(
    <UndoHistoryProvider
      canUndo={canUndo}
      canRedo={canRedo}
      onUndo={onUndo}
      onRedo={onRedo}
    >
      <UndoHistoryShortcuts />
      <input aria-label="Text input" />
      <input aria-label="Read-only input" readOnly />
      <input
        aria-label="Passthrough input"
        {...UNDO_HISTORY_PASSTHROUGH_PROPS}
      />
      <div role="dialog" aria-label="Popover">
        <button>Popover button</button>
      </div>
      <div aria-label="Rich editor" contentEditable tabIndex={0} />
      <div
        aria-label="Passthrough editor"
        contentEditable
        tabIndex={0}
        {...UNDO_HISTORY_PASSTHROUGH_PROPS}
      />
      <div aria-label="Code editor" role="textbox" tabIndex={0} />
      <button>Page button</button>
    </UndoHistoryProvider>,
  );

  return { onUndo, onRedo };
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

  it("undoes the page change from a read-only input", async () => {
    const { onUndo } = setup();

    await userEvent.click(screen.getByLabelText("Read-only input"));
    await userEvent.keyboard("{Meta>}z{/Meta}");

    expect(onUndo).toHaveBeenCalledTimes(1);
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

  it("undoes and redoes the page change from a passthrough content-editable element", async () => {
    const { onUndo, onRedo } = setup();

    const editor = screen.getByLabelText("Passthrough editor");
    await userEvent.click(editor);
    const undoEvent = pressKeys(editor);
    const redoEvent = pressKeys(editor, { shiftKey: true });

    expect(undoEvent.defaultPrevented).toBe(true);
    expect(redoEvent.defaultPrevented).toBe(true);
    expect(onUndo).toHaveBeenCalledTimes(1);
    expect(onRedo).toHaveBeenCalledTimes(1);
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
