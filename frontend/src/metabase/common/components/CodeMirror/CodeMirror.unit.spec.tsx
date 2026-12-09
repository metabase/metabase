jest.unmock("@uiw/react-codemirror");

import {
  SearchQuery,
  findNext,
  openSearchPanel,
  replaceNext,
  searchPanelOpen,
  setSearchQuery,
} from "@codemirror/search";
import type { EditorView } from "@codemirror/view";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useMemo, useState } from "react";

import { defer } from "metabase/utils/promise";

import { CodeMirror, type CodeMirrorProps } from "./CodeMirror";

type SetupOpts = Pick<
  CodeMirrorProps,
  | "value"
  | "indentWithTab"
  | "tabMovesFocus"
  | "editable"
  | "readOnly"
  | "tabIndex"
  | "autoFocus"
>;

async function setup({
  value = "value",
  indentWithTab,
  tabMovesFocus,
  editable,
  readOnly,
  tabIndex,
  autoFocus = true,
}: SetupOpts = {}) {
  const created = defer<EditorView>();
  const onChange = jest.fn();
  const onFormat = jest.fn();
  render(
    <>
      <button>Previous</button>
      <CodeMirror
        value={value}
        autoFocus={autoFocus}
        indentWithTab={indentWithTab}
        tabMovesFocus={tabMovesFocus}
        editable={editable}
        readOnly={readOnly}
        tabIndex={tabIndex}
        onChange={onChange}
        onFormat={onFormat}
        onCreateEditor={created.resolve}
      />
      <button>Next</button>
    </>,
  );
  return { view: await created.promise, onChange, onFormat };
}

function SearchReplaceHarness({
  initialValue,
  onEditorReady,
}: {
  initialValue: string;
  onEditorReady: (view: EditorView) => void;
}) {
  const [value, setValue] = useState(initialValue);
  const basicSetup = useMemo(
    () => ({
      lineNumbers: false,
      foldGutter: false,
      highlightActiveLine: false,
      highlightActiveLineGutter: false,
    }),
    [],
  );

  return (
    <CodeMirror
      value={value}
      onChange={setValue}
      basicSetup={basicSetup}
      onCreateEditor={(view) => onEditorReady(view)}
    />
  );
}

describe("CodeMirror", () => {
  it("keeps custom Tab indentation and backward focus when built-in bindings are disabled", async () => {
    const { view } = await setup({ indentWithTab: false });
    await userEvent.tab();
    expect(view.state.doc.toString()).toBe("  value");
    expect(view.hasFocus).toBe(true);
    await userEvent.tab({ shift: true });
    expect(screen.getByRole("button", { name: "Previous" })).toHaveFocus();
  });

  it("moves focus with Tab when navigation is enabled", async () => {
    const { view } = await setup({ tabMovesFocus: true });
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Next" })).toHaveFocus();
    expect(view.state.doc.toString()).toBe("value");
  });

  describe("non-editable editor (metabase#67160)", () => {
    const value = "SELECT *\nFROM orders";

    // Browsers do not focus an element with contenteditable="false" unless it
    // has a tabindex; jsdom does, so the tabindex is what the test can check.
    it("can take focus, so Mod+A selects its text", async () => {
      const { view } = await setup({ value, editable: false, readOnly: true });
      expect(view.contentDOM).toHaveAttribute("contenteditable", "false");
      expect(view.contentDOM).toHaveAttribute("tabindex", "0");

      await userEvent.click(view.contentDOM);
      await userEvent.keyboard("{Control>}a{/Control}");
      expect(view.hasFocus).toBe(true);
      expect(view.state.selection.main.from).toBe(0);
      expect(view.state.selection.main.to).toBe(value.length);
    });

    it.each([
      ["a letter", "x"],
      ["Tab", "{Tab}"],
      ["Shift-Tab", "{Shift>}{Tab}{/Shift}"],
      ["Tab after Mod-a", "{Control>}a{/Control}{Tab}"],
      ["Shift-Mod-f", "{Control>}{Shift>}f{/Shift}{/Control}"],
      ["Enter", "{Enter}"],
      ["Mod-Enter", "{Control>}{Enter}{/Control}"],
      ["Backspace", "{Backspace}"],
      ["Delete", "{Delete}"],
      ["Mod-Backspace", "{Control>}{Backspace}{/Control}"],
      ["Mod-z", "{Control>}z{/Control}"],
      ["Mod-y", "{Control>}y{/Control}"],
      ["Shift-Mod-z", "{Control>}{Shift>}z{/Shift}{/Control}"],
      ["Mod-/", "{Control>}/{/Control}"],
      ["Shift-Alt-a", "{Shift>}{Alt>}a{/Alt}{/Shift}"],
      ["Mod-]", "{Control>}]{/Control}"],
      ["Mod-[", "{Control>}[[{/Control}"],
      ["Mod-Alt-\\", "{Control>}{Alt>}\\{/Alt}{/Control}"],
      ["Alt-ArrowUp", "{Alt>}{ArrowUp}{/Alt}"],
      ["Alt-ArrowDown", "{Alt>}{ArrowDown}{/Alt}"],
      ["Shift-Alt-ArrowDown", "{Shift>}{Alt>}{ArrowDown}{/Alt}{/Shift}"],
      ["Shift-Mod-k", "{Control>}{Shift>}k{/Shift}{/Control}"],
      ["Mod-j", "{Control>}j{/Control}"],
      ["Mod-k", "{Control>}k{/Control}"],
    ])("leaves its text unchanged on %s", async (_name, keys) => {
      const { view, onChange, onFormat } = await setup({
        value,
        editable: false,
        readOnly: true,
      });
      await userEvent.click(view.contentDOM);
      await userEvent.keyboard(keys);
      expect(view.state.doc.toString()).toBe(value);
      expect(onChange).not.toHaveBeenCalled();
      expect(onFormat).not.toHaveBeenCalled();
    });

    it("leaves its text unchanged on cut and paste", async () => {
      const { view, onChange } = await setup({
        value,
        editable: false,
        readOnly: true,
      });
      await userEvent.click(view.contentDOM);
      await userEvent.keyboard("{Control>}a{/Control}");
      await userEvent.cut();
      await userEvent.paste("DROP TABLE orders");
      expect(view.state.doc.toString()).toBe(value);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("is read-only when the caller sets only editable={false}", async () => {
      const { view, onChange } = await setup({ value, editable: false });
      await userEvent.click(view.contentDOM);
      await userEvent.keyboard("{Tab}{Enter}{Backspace}");
      expect(view.state.readOnly).toBe(true);
      expect(view.state.doc.toString()).toBe(value);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("lets Tab and Shift-Tab move focus out", async () => {
      const { view } = await setup({ value, editable: false, readOnly: true });
      await userEvent.click(view.contentDOM);
      await userEvent.tab();
      expect(screen.getByRole("button", { name: "Next" })).toHaveFocus();

      await userEvent.click(view.contentDOM);
      await userEvent.tab({ shift: true });
      expect(screen.getByRole("button", { name: "Previous" })).toHaveFocus();
    });

    it("keeps a tabIndex that the caller passes", async () => {
      const { view } = await setup({
        editable: false,
        readOnly: true,
        tabIndex: -1,
      });
      expect(view.contentDOM).toHaveAttribute("tabindex", "-1");
    });

    it("does not take focus on mount", async () => {
      const { view } = await setup({ editable: false, readOnly: true });
      expect(view.hasFocus).toBe(false);
    });

    it("lets an editable editor take focus on mount", async () => {
      const { view } = await setup();
      await waitFor(() => expect(view.hasFocus).toBe(true));
    });

    it("lets an editable editor format with Shift-Mod-f", async () => {
      const { onFormat } = await setup();
      await userEvent.keyboard("{Control>}{Shift>}f{/Shift}{/Control}");
      expect(onFormat).toHaveBeenCalledTimes(1);
    });

    it("adds no tabindex to an editable editor", async () => {
      const { view } = await setup({ autoFocus: false });
      expect(view.contentDOM).toHaveAttribute("contenteditable", "true");
      expect(view.contentDOM).not.toHaveAttribute("tabindex");
    });
  });

  it("keeps the find/replace panel open while matches remain and closes after the last replace", async () => {
    const initialValue = "test1, test2, test1, test3";
    let editorView: EditorView | undefined;

    render(
      <SearchReplaceHarness
        initialValue={initialValue}
        onEditorReady={(view) => {
          editorView = view;
        }}
      />,
    );

    await waitFor(() => {
      expect(editorView).toBeDefined();
    });

    openSearchPanel(editorView!);

    editorView!.dispatch({
      effects: setSearchQuery.of(
        new SearchQuery({
          search: "test1",
          replace: "X",
        }),
      ),
    });

    await act(async () => {
      findNext(editorView!);
      replaceNext(editorView!);
    });

    expect(searchPanelOpen(editorView!.state)).toBe(true);
    expect(editorView!.state.doc.toString()).toBe("X, test2, test1, test3");

    await act(async () => {
      replaceNext(editorView!);
    });

    await waitFor(() => {
      expect(searchPanelOpen(editorView!.state)).toBe(false);
    });
    expect(editorView!.state.doc.toString()).toBe("X, test2, X, test3");
  });
});
