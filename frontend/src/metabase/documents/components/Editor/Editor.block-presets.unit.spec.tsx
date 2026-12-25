import userEvent from "@testing-library/user-event";
import type { JSONContent, Editor as TiptapEditor } from "@tiptap/react";

import {
  setupDatabasesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import { Editor } from "./Editor";

const CONTENT: JSONContent = {
  type: "doc",
  content: [
    {
      type: "paragraph",
      content: [{ type: "text", text: "Summary" }],
    },
  ],
};

interface SetupOpts {
  initialContent?: JSONContent | null;
  editable?: boolean;
}

const setup = async ({
  initialContent = CONTENT,
  editable = true,
}: SetupOpts = {}) => {
  let editor: TiptapEditor | null = null;
  setupDatabasesEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  renderWithProviders(
    <Editor
      initialContent={initialContent}
      editable={editable}
      onEditorReady={(readyEditor) => {
        editor = readyEditor;
      }}
    />,
  );
  await waitFor(() => expect(editor).not.toBeNull());
  await screen.findByTestId("document-content");
  return checkNotNull<TiptapEditor>(editor);
};

const queryPresets = () =>
  screen.queryByRole("group", {
    name: "Add a block to the end of the document",
  });

describe("Editor block presets", () => {
  it("adds the block of a preset after the last block of the document", async () => {
    const editor = await setup();
    await waitFor(() => expect(editor.getText()).toContain("Summary"));

    await userEvent.click(
      within(checkNotNull(queryPresets())).getByRole("button", {
        name: "Quote",
      }),
    );

    const blocks = editor.getJSON().content ?? [];
    expect(blocks.map((block) => block.type)).toEqual([
      "paragraph",
      "blockquote",
      "paragraph",
    ]);
    expect(blocks[0]).toMatchObject({
      content: [{ type: "text", text: "Summary" }],
    });
  });

  it("turns the paragraph of an empty document into the block of a preset", async () => {
    const editor = await setup({ initialContent: null });

    await userEvent.click(
      within(checkNotNull(queryPresets())).getByRole("button", {
        name: "Code block",
      }),
    );

    const blocks = editor.getJSON().content ?? [];
    expect(blocks.map((block) => block.type)).toEqual([
      "codeBlock",
      "paragraph",
    ]);
  });

  it("does not show the presets when the document is read-only", async () => {
    await setup({ editable: false });

    expect(queryPresets()).not.toBeInTheDocument();
  });
});
