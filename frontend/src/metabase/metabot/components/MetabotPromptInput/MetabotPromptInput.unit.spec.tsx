import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { EditorState } from "@tiptap/pm/state";
import type { Editor } from "@tiptap/react";
import fetchMock from "fetch-mock";
import { Suspense, createRef, startTransition } from "react";

import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, fireEvent, renderWithProviders } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { MetabotPromptInputRef } from "metabase/metabot";
import { MetabotMentionPluginKey } from "metabase/metabot/components/editor-extensions/MetabotMention/MetabotMentionExtension";
import type { SuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/types";
import { defer } from "metabase/utils/promise";
import {
  createMockCollection,
  createMockDatabase,
} from "metabase-types/api/mocks";

import { MetabotPromptInput } from "./MetabotPromptInput";

const defaultProps = {
  value: "",
  disabled: false,
  onChange: jest.fn(),
  onStop: jest.fn(),
  suggestionConfig: {
    // Unjustified type cast. FIXME
    suggestionModels: ["table", "database"] as SuggestionModel[],
  },
};

const setup = (props = {}) => {
  const settings = mockSettings({ "site-url": "http://localhost:3000" });
  const rootCollection = createMockCollection(ROOT_COLLECTION);

  setupDatabasesEndpoints([createMockDatabase({ id: 1, name: "DB 1" })]);
  setupCollectionByIdEndpoint({
    collections: [rootCollection],
  });
  setupSearchEndpoints([]);

  return renderWithProviders(
    <MetabotPromptInput {...defaultProps} {...props} autoFocus />,
    {
      storeInitialState: createMockState({ settings }),
    },
  );
};

const getEditor = () => screen.getByRole("textbox");

describe("MetabotPromptInput", () => {
  it("should not call onSubmit when mention popover is open", async () => {
    const onSubmit = jest.fn();
    setup({ onSubmit });

    await userEvent.type(getEditor(), "@");
    await userEvent.keyboard("{Enter}");

    expect(onSubmit).not.toHaveBeenCalled();
  });

  it("should not call onStop on escape while mention popover is open", async () => {
    const onStop = jest.fn();
    setup({ onStop });

    await userEvent.type(getEditor(), "@");
    await userEvent.keyboard("{Escape}");

    expect(onStop).not.toHaveBeenCalled();
  });

  it("should call onStop on escape when mention popover is not open", async () => {
    const onStop = jest.fn();
    setup({ onStop });

    await userEvent.type(getEditor(), "hi");
    await userEvent.keyboard("{Escape}");

    expect(onStop).toHaveBeenCalledTimes(1);
  });

  it("keeps the committed keyboard actions while a new prompt suspends", () => {
    const pending = defer<void>();
    const onSubmit = jest.fn<void, []>();
    const onStop = jest.fn<void, []>();
    const pendingSubmit = jest.fn<void, []>();
    const pendingStop = jest.fn<void, []>();

    function PendingPrompt({ shouldSuspend }: { shouldSuspend: boolean }) {
      if (shouldSuspend) {
        throw pending.promise;
      }
      return null;
    }

    const renderPrompt = (shouldSuspend: boolean) => (
      <Suspense fallback="Loading prompt">
        <MetabotPromptInput
          {...defaultProps}
          onSubmit={shouldSuspend ? pendingSubmit : onSubmit}
          onStop={shouldSuspend ? pendingStop : onStop}
        />
        <PendingPrompt shouldSuspend={shouldSuspend} />
      </Suspense>
    );

    const { rerender } = renderWithProviders(renderPrompt(false));
    act(() => {
      startTransition(() => rerender(renderPrompt(true)));
    });
    fireEvent.keyDown(getEditor(), { key: "Enter" });
    fireEvent.keyDown(getEditor(), { key: "Escape" });
    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onStop).toHaveBeenCalledTimes(1);
    expect(pendingSubmit).not.toHaveBeenCalled();
    expect(pendingStop).not.toHaveBeenCalled();
  });

  it("should open the mention popup if @ is typed", async () => {
    const ref = createRef<MetabotPromptInputRef>();
    setup({ ref });

    await userEvent.type(getEditor(), "@");

    // Unjustified type cast. FIXME
    const editor = ref.current as { view: { state: EditorState } } | null;
    expect(editor).toBeTruthy();
    const mentionState = MetabotMentionPluginKey.getState(editor!.view.state);
    expect(mentionState?.active).toBe(true);
  });

  it("places the caret at the end of a prompt seeded on mount", async () => {
    const ref = createRef<MetabotPromptInputRef>();
    setup({ ref, value: "Create a transform that " });

    // The imperative handle is `Object.assign(editor, …)`, so `ref.current` is the
    // underlying tiptap Editor at runtime; the public ref type just narrows it.
    const editor = ref.current as unknown as Editor;
    await waitFor(() => {
      const { selection, doc } = editor.state;
      expect(selection.empty).toBe(true);
      expect(selection.from).toBe(doc.content.size - 1);
    });
  });

  it("moves the caret to the end when the value is changed externally", async () => {
    const ref = createRef<MetabotPromptInputRef>();
    const { rerender } = setup({ ref, value: "" });

    rerender(
      <MetabotPromptInput
        {...defaultProps}
        ref={ref}
        value="Create a transform that "
        autoFocus
      />,
    );

    // The imperative handle is `Object.assign(editor, …)`, so `ref.current` is the
    // underlying tiptap Editor at runtime; the public ref type just narrows it.
    const editor = ref.current as unknown as Editor;
    await waitFor(() => {
      const { selection, doc } = editor.state;
      expect(selection.from).toBe(doc.content.size - 1);
    });
  });

  it("should close mention popup if {escape} is pressed", async () => {
    setup();

    await userEvent.type(getEditor(), "@");

    expect(await screen.findByTestId("mini-picker")).toBeInTheDocument();

    await userEvent.keyboard("{Escape}");

    await waitFor(() => {
      expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
    });
  });

  it("should scope mention search to the currently selected database after a database change", async () => {
    const suggestionModels: SuggestionModel[] = ["table"];

    const typeMentionQueryAndGetSearchDbId = async () => {
      await userEvent.type(getEditor(), "@ord");
      await waitFor(() => {
        expect(fetchMock.callHistory.lastCall("path:/api/search")).toBeTruthy();
      });
      const lastCall = fetchMock.callHistory.lastCall("path:/api/search");
      return new URL(lastCall!.url).searchParams.get("table_db_id");
    };

    const { rerender } = setup({
      suggestionConfig: { suggestionModels, onlyDatabaseId: 1 },
    });

    expect(await typeMentionQueryAndGetSearchDbId()).toBe("1");

    await userEvent.keyboard("{Escape}");
    fetchMock.clearHistory();

    rerender(
      <MetabotPromptInput
        {...defaultProps}
        suggestionConfig={{ suggestionModels, onlyDatabaseId: 2 }}
        autoFocus
      />,
    );

    expect(await typeMentionQueryAndGetSearchDbId()).toBe("2");
  });
});
