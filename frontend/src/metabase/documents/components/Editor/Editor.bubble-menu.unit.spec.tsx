import userEvent from "@testing-library/user-event";
import type { JSONContent, Editor as TiptapEditor } from "@tiptap/react";

import {
  setupDatabasesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import { Editor } from "./Editor";

const CONTENT: JSONContent = {
  type: "doc",
  content: [
    {
      type: "codeBlock",
      content: [{ type: "text", text: "SELECT 1" }],
    },
  ],
};

const setup = async () => {
  let editor: TiptapEditor | null = null;
  setupDatabasesEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  renderWithProviders(
    <Editor
      initialContent={CONTENT}
      onEditorReady={(readyEditor) => {
        editor = readyEditor;
      }}
    />,
  );
  await waitFor(() => expect(editor?.getText()).toContain("SELECT 1"));
  return checkNotNull<TiptapEditor>(editor);
};

describe("Editor bubble menu", () => {
  it("should only offer code block button inside code block (metabase#87628)", async () => {
    const editor = await setup();

    act(() => {
      editor.chain().focus().setTextSelection({ from: 1, to: 7 }).run();
    });

    const codeBlockButton = await screen.findByRole(
      "button",
      { name: "code_block icon" },
      { timeout: 2000 },
    );
    expect(
      screen.queryByRole("button", { name: "text_bold icon" }),
    ).not.toBeInTheDocument();

    await userEvent.click(codeBlockButton);
    await waitFor(() => expect(editor.isActive("codeBlock")).toBe(false));
    expect(editor.getText()).toContain("SELECT 1");
  });
});
