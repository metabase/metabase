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

type SetupOpts = Pick<CodeMirrorProps, "indentWithTab" | "tabMovesFocus">;

async function setup({ indentWithTab, tabMovesFocus }: SetupOpts = {}) {
  const created = defer<EditorView>();
  render(
    <>
      <button>Previous</button>
      <CodeMirror
        value="value"
        autoFocus
        indentWithTab={indentWithTab}
        tabMovesFocus={tabMovesFocus}
        onCreateEditor={created.resolve}
      />
      <button>Next</button>
    </>,
  );
  return { view: await created.promise };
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

  describe("read-only editor that is not editable (metabase#67160)", () => {
    const value = "SELECT *\nFROM orders";

    async function setupEditor(props: Partial<CodeMirrorProps>) {
      const created = defer<EditorView>();
      render(
        <CodeMirror
          value={value}
          onCreateEditor={created.resolve}
          {...props}
        />,
      );
      return created.promise;
    }

    // Browsers do not focus an element with contenteditable="false" unless it
    // has a tabindex; jsdom does, so the tabindex is what the test can check.
    it("can take focus, so Mod+A selects its text", async () => {
      const view = await setupEditor({ editable: false, readOnly: true });
      expect(view.contentDOM).toHaveAttribute("contenteditable", "false");
      expect(view.contentDOM).toHaveAttribute("tabindex", "0");

      await userEvent.click(view.contentDOM);
      await userEvent.keyboard("{Control>}a{/Control}");
      expect(view.hasFocus).toBe(true);
      expect(view.state.selection.main.from).toBe(0);
      expect(view.state.selection.main.to).toBe(value.length);
    });

    it("cannot be typed in", async () => {
      const view = await setupEditor({ editable: false, readOnly: true });
      await userEvent.click(view.contentDOM);
      await userEvent.keyboard("x");
      expect(view.state.doc.toString()).toBe(value);
    });

    it("keeps a tabIndex that the caller passes", async () => {
      const view = await setupEditor({
        editable: false,
        readOnly: true,
        tabIndex: -1,
      });
      expect(view.contentDOM).toHaveAttribute("tabindex", "-1");
    });

    it("does not take focus on mount", async () => {
      const view = await setupEditor({
        editable: false,
        readOnly: true,
        autoFocus: true,
      });
      expect(view.hasFocus).toBe(false);
    });

    it("lets an editable editor take focus on mount", async () => {
      const view = await setupEditor({ autoFocus: true });
      await waitFor(() => expect(view.hasFocus).toBe(true));
    });

    it("adds no tabindex to an editable editor", async () => {
      const view = await setupEditor({});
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
