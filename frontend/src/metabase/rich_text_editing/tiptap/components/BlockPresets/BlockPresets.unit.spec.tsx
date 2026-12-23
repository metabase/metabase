import userEvent from "@testing-library/user-event";
import { type Editor, Node } from "@tiptap/core";
import { EditorContent, useEditor } from "@tiptap/react";
import { StarterKit } from "@tiptap/starter-kit";
import { createPortal } from "react-dom";

import {
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import {
  DEFAULT_EDITOR_CAPABILITIES,
  DEFAULT_EDITOR_HOST,
  type EditorCapabilities,
  EditorHostProvider,
} from "metabase/rich_text_editing/tiptap/EditorHost";
import type {
  NewQuestionModalProps,
  NewQuestionModals,
  NewQuestionOption,
} from "metabase/rich_text_editing/tiptap/extensions/Command/types";
import {
  createMockRecentCollectionItem,
  createMockSearchResult,
} from "metabase-types/api/mocks";

import { BlockPresets } from "./BlockPresets";

const Metabot = Node.create({
  name: "metabot",
  group: "block",
  content: "inline*",
  renderHTML: () => ["div", 0],
});

const CardEmbed = Node.create({
  name: "cardEmbed",
  atom: true,
  addAttributes: () => ({ id: { default: null } }),
  renderHTML: () => ["div"],
});

const ResizeNode = Node.create({
  name: "resizeNode",
  group: "block",
  content: "cardEmbed",
  renderHTML: () => ["div", 0],
});

const RECENT_ITEMS = [
  createMockRecentCollectionItem({
    id: 6,
    name: "Recent Card",
    model: "card",
    display: "bar",
  }),
];

const SEARCH_ITEMS = [
  createMockSearchResult({
    id: 2,
    name: "Orders by category",
    model: "card",
    display: "pie",
  }),
];

// The real modals render in a portal, outside the picker dropdown.
const NativeQuestionModalStub = ({ onSave, onClose }: NewQuestionModalProps) =>
  createPortal(
    <div role="dialog" aria-label="Native question modal">
      <button onClick={() => onSave(-1, "Draft")}>Save and use</button>
      <button onClick={onClose}>Cancel</button>
    </div>,
    document.body,
  );

const NEW_QUESTION_MODALS: NewQuestionModals = {
  notebook: () => null,
  native: NativeQuestionModalStub,
};

const NEW_QUESTION_OPTIONS: NewQuestionOption[] = [
  { value: "notebook", label: "New Question", icon: "insight" },
  { value: "native", label: "New SQL query", icon: "sql" },
];

interface SetupOpts {
  content?: string;
  capabilities?: EditorCapabilities;
  newQuestionOptions?: NewQuestionOption[];
  metabotCommand?: { name: string } | null;
}

const setup = ({
  content = "<p>Text</p>",
  capabilities = DEFAULT_EDITOR_CAPABILITIES,
  newQuestionOptions = NEW_QUESTION_OPTIONS,
  metabotCommand = null,
}: SetupOpts = {}) => {
  let editor: Editor | null = null;
  const useNewQuestionOptions = () => newQuestionOptions;

  setupRecentViewsEndpoints(RECENT_ITEMS);
  setupSearchEndpoints(SEARCH_ITEMS);

  function TestEditor() {
    const instance = useEditor({
      extensions: [StarterKit, CardEmbed, ResizeNode, Metabot],
      content,
      immediatelyRender: true,
    });

    editor = instance;

    return (
      <EditorHostProvider value={{ ...DEFAULT_EDITOR_HOST, capabilities }}>
        <EditorContent editor={instance} />
        <BlockPresets
          editor={instance}
          useNewQuestionOptions={useNewQuestionOptions}
          newQuestionModals={NEW_QUESTION_MODALS}
          metabotCommand={metabotCommand}
        />
      </EditorHostProvider>
    );
  }

  renderWithProviders(<TestEditor />);

  return {
    // The trailing-node extension adds an empty paragraph after a last block
    // that is not a paragraph.
    getBlockTypes: () =>
      (editor?.getJSON().content ?? []).map((block) => block.type),
    getBlocks: () => editor?.getJSON().content ?? [],
  };
};

const getPresets = () =>
  screen.getByRole("group", {
    name: "Add a block to the end of the document",
  });

const getPreset = (name: string) =>
  within(getPresets()).getByRole("button", { name });

describe("BlockPresets", () => {
  it("shows the presets with the names of the command menu", () => {
    setup();

    expect(
      within(getPresets())
        .getAllByRole("button")
        .map((button) => button.textContent),
    ).toEqual(["Chart", "HHeading", "List", "Quote", "Code block"]);
  });

  it("does not show the chart preset when the host does not allow charts", () => {
    setup({
      capabilities: { ...DEFAULT_EDITOR_CAPABILITIES, canEmbedCharts: false },
    });

    expect(
      within(getPresets()).queryByRole("button", { name: "Chart" }),
    ).not.toBeInTheDocument();
    expect(getPreset("Heading")).toBeInTheDocument();
  });

  it("adds a block at the end of the document from a button", async () => {
    const { getBlockTypes } = setup();

    await userEvent.click(getPreset("Code block"));

    expect(getBlockTypes()).toEqual(["paragraph", "codeBlock", "paragraph"]);
  });

  it("offers the heading levels and adds the selected one", async () => {
    const { getBlocks } = setup();

    await userEvent.click(getPreset("Heading"));
    expect(
      (await screen.findAllByRole("menuitem")).map((item) => item.textContent),
    ).toEqual(["H1Heading 1", "H2Heading 2", "H3Heading 3"]);
    await userEvent.click(screen.getByRole("menuitem", { name: /Heading 2/ }));

    expect(getBlocks()[1]).toMatchObject({
      type: "heading",
      attrs: { level: 2 },
    });
  });

  it("offers the list types and adds the selected one", async () => {
    const { getBlockTypes } = setup();

    await userEvent.click(getPreset("List"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Numbered list/ }),
    );

    expect(getBlockTypes()).toEqual(["paragraph", "orderedList", "paragraph"]);
  });

  it("can be operated with the keyboard", async () => {
    const { getBlockTypes } = setup();

    getPreset("Quote").focus();
    await userEvent.keyboard("{Enter}");

    expect(getBlockTypes()).toEqual(["paragraph", "blockquote", "paragraph"]);
  });

  describe("Metabot button", () => {
    it("is not in the row without a Metabot command", () => {
      setup();

      expect(
        within(getPresets()).queryByRole("button", { name: /Ask/ }),
      ).not.toBeInTheDocument();
    });

    it("is not in the row when the host does not allow Metabot", () => {
      setup({
        metabotCommand: { name: "Metabot" },
        capabilities: { ...DEFAULT_EDITOR_CAPABILITIES, canUseMetabot: false },
      });

      expect(
        within(getPresets()).queryByRole("button", { name: /Ask/ }),
      ).not.toBeInTheDocument();
    });

    it("adds a Metabot block at the end of the document", async () => {
      const { getBlockTypes } = setup({ metabotCommand: { name: "Metabot" } });

      await userEvent.click(getPreset("Ask Metabot"));

      expect(getBlockTypes()).toEqual(["paragraph", "metabot", "paragraph"]);
    });

    it("turns an empty last paragraph into the Metabot block", async () => {
      const { getBlockTypes } = setup({
        content: "<p>Text</p><p></p>",
        metabotCommand: { name: "Metabot" },
      });

      await userEvent.click(getPreset("Ask Metabot"));

      expect(getBlockTypes()).toEqual(["paragraph", "metabot", "paragraph"]);
    });
  });

  describe("chart preset", () => {
    it("adds the chart that the user selects in the picker", async () => {
      const { getBlocks, getBlockTypes } = setup();

      await userEvent.click(getPreset("Chart"));
      expect(
        await screen.findByRole("textbox", { name: "Search for a chart" }),
      ).toHaveFocus();
      expect(getBlockTypes()).toEqual(["paragraph"]);
      await userEvent.click(
        await screen.findByRole("option", { name: /Recent Card/ }),
      );

      expect(getBlockTypes()).toEqual(["paragraph", "resizeNode", "paragraph"]);
      expect(getBlocks()[1]).toMatchObject({
        content: [{ type: "cardEmbed", attrs: { id: 6 } }],
      });
      expect(
        screen.queryByRole("textbox", { name: "Search for a chart" }),
      ).not.toBeInTheDocument();
    });

    it("finds charts by name", async () => {
      const { getBlocks } = setup();

      await userEvent.click(getPreset("Chart"));
      await userEvent.type(
        await screen.findByRole("textbox", { name: "Search for a chart" }),
        "Ord",
      );
      await userEvent.click(
        await screen.findByRole("option", { name: /Orders by category/ }),
      );

      expect(getBlocks()[1]).toMatchObject({
        content: [{ type: "cardEmbed", attrs: { id: 2 } }],
      });
    });

    it("adds nothing when the user closes the picker", async () => {
      const { getBlockTypes } = setup();

      await userEvent.click(getPreset("Chart"));
      await screen.findByRole("option", { name: /Recent Card/ });
      await userEvent.keyboard("{Escape}");

      expect(
        screen.queryByRole("option", { name: /Recent Card/ }),
      ).not.toBeInTheDocument();
      expect(getBlockTypes()).toEqual(["paragraph"]);
    });

    it("adds a new chart that the user creates", async () => {
      const { getBlocks } = setup();

      await userEvent.click(getPreset("Chart"));
      await userEvent.click(
        await screen.findByRole("option", { name: /New chart/ }),
      );
      await userEvent.click(
        await screen.findByRole("option", { name: /New SQL query/ }),
      );
      await userEvent.click(
        within(
          await screen.findByRole("dialog", { name: "Native question modal" }),
        ).getByRole("button", { name: "Save and use" }),
      );

      expect(getBlocks()[1]).toMatchObject({
        content: [{ type: "cardEmbed", attrs: { id: -1 } }],
      });
    });

    it("adds nothing when the user cancels the new chart", async () => {
      const { getBlockTypes } = setup();

      await userEvent.click(getPreset("Chart"));
      await userEvent.click(
        await screen.findByRole("option", { name: /New chart/ }),
      );
      await userEvent.click(
        await screen.findByRole("option", { name: /New SQL query/ }),
      );
      await userEvent.click(
        within(
          await screen.findByRole("dialog", { name: "Native question modal" }),
        ).getByRole("button", { name: "Cancel" }),
      );

      expect(
        screen.queryByRole("dialog", { name: "Native question modal" }),
      ).not.toBeInTheDocument();
      expect(getBlockTypes()).toEqual(["paragraph"]);
    });
  });
});
