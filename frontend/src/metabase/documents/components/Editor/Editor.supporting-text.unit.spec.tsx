import type { JSONContent, Editor as TiptapEditor } from "@tiptap/react";

import { renderWithProviders, screen, waitFor } from "__support__/ui";

import { Editor } from "./Editor";

const CONTENT: JSONContent = {
  type: "doc",
  content: [
    {
      type: "resizeNode",
      content: [
        {
          type: "flexContainer",
          content: [
            {
              type: "supportingText",
              content: [{ type: "paragraph" }],
            },
          ],
        },
      ],
    },
  ],
};

const setup = async ({ editable }: { editable: boolean }) => {
  let editor: TiptapEditor | null = null;
  renderWithProviders(
    <Editor
      initialContent={CONTENT}
      editable={editable}
      onEditorReady={(readyEditor) => {
        editor = readyEditor;
      }}
    />,
  );
  await waitFor(() => expect(editor).not.toBeNull());
  expect(
    await screen.findByTestId("document-card-supporting-text"),
  ).toBeInTheDocument();
};

describe("Editor supporting text", () => {
  it("shows placeholder of empty supporting text when editable", async () => {
    await setup({ editable: true });

    expect(
      screen.getByText("Write whatever you'd like to"),
    ).toBeInTheDocument();
  });

  it("hides placeholder of empty supporting text when read-only", async () => {
    await setup({ editable: false });

    expect(
      screen.queryByText("Write whatever you'd like to"),
    ).not.toBeInTheDocument();
  });
});
