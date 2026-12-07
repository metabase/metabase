jest.unmock("@uiw/react-codemirror");

import { hasNextSnippetField, snippet } from "@codemirror/autocomplete";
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

  describe("onFormat", () => {
    const pressFormat = (view: EditorView) =>
      view.contentDOM.dispatchEvent(
        new KeyboardEvent("keydown", {
          key: "f",
          code: "KeyF",
          altKey: true,
          shiftKey: true,
          bubbles: true,
          cancelable: true,
        }),
      );

    async function setup() {
      let view: EditorView | undefined;
      const renderEditor = (onFormat?: () => void) => (
        <CodeMirror
          value=""
          onFormat={onFormat}
          onCreateEditor={(editorView) => {
            view = editorView;
          }}
        />
      );
      const { rerender } = render(renderEditor(jest.fn()));
      await waitFor(() => expect(view).toBeDefined());
      if (view == null) {
        throw new Error("The editor wasn't created");
      }
      const editorView = view;
      const setOnFormat = (onFormat?: () => void) =>
        rerender(renderEditor(onFormat));
      return { view: editorView, setOnFormat };
    }

    it("keeps a snippet's fields when onFormat changes", async () => {
      const { view, setOnFormat } = await setup();
      act(() => {
        snippet("concat(${1:a}, ${2:b})${}")(view, null, 0, 0);
      });
      expect(hasNextSnippetField(view.state)).toBe(true);

      setOnFormat(undefined);

      expect(hasNextSnippetField(view.state)).toBe(true);
    });

    it("calls the latest onFormat with Alt+Shift+F", async () => {
      const { view, setOnFormat } = await setup();
      const onFormat = jest.fn();
      setOnFormat(onFormat);

      act(() => {
        pressFormat(view);
      });

      expect(onFormat).toHaveBeenCalledTimes(1);
    });

    it("lets Alt+Shift+F through without onFormat", async () => {
      const { view, setOnFormat } = await setup();
      setOnFormat(undefined);

      let isDefaultAllowed = false;
      act(() => {
        isDefaultAllowed = pressFormat(view);
      });

      expect(isDefaultAllowed).toBe(true);
    });
  });
});
