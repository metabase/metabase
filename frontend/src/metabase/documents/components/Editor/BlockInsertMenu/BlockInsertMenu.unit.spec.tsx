import userEvent from "@testing-library/user-event";
import type { JSONContent, Editor as TiptapEditor } from "@tiptap/react";
import { createRef } from "react";

import {
  setupDatabasesEndpoints,
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import {
  createMockDatabase,
  createMockRecentCollectionItem,
} from "metabase-types/api/mocks";

import { Editor } from "../Editor";

import { getBlockTop, mockBlockLayout } from "./test-utils";

const paragraph = (text: string): JSONContent => ({
  type: "paragraph",
  content: [{ type: "text", text }],
});

const CONTENT: JSONContent = {
  type: "doc",
  content: [paragraph("One"), paragraph("Two"), paragraph("Three")],
};

const RECENT_CARD = createMockRecentCollectionItem({
  id: 7,
  name: "Recent Card",
  model: "card",
  display: "bar",
});

interface SetupOpts {
  editable?: boolean;
  withBlockInsertMenu?: boolean;
}

const setup = async ({
  editable = true,
  withBlockInsertMenu = true,
}: SetupOpts = {}) => {
  setupDatabasesEndpoints([createMockDatabase()]);
  setupSearchEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  setupRecentViewsEndpoints([RECENT_CARD]);

  let readyEditor: TiptapEditor | null = null;
  const containerRef = createRef<HTMLDivElement>();
  renderWithProviders(
    <Editor
      initialContent={CONTENT}
      editable={editable}
      withBlockInsertMenu={withBlockInsertMenu}
      editorContainerRef={containerRef}
      onEditorReady={(editor) => {
        readyEditor = editor;
      }}
    />,
  );
  await waitFor(() => expect(readyEditor?.getText()).toContain("Three"));
  const editor = checkNotNull<TiptapEditor>(readyEditor);
  mockBlockLayout(editor);
  const container = checkNotNull(containerRef.current);

  /** Moves the pointer over the top-level block at `index` */
  const hoverBlock = (index: number) => {
    fireEvent.mouseMove(container, { clientY: getBlockTop(index) + 1 });
  };

  // `userEvent.click` moves the pointer to the top of the page first, and that
  // changes the hovered block
  const openMenu = async (index: number, options?: { altKey: boolean }) => {
    hoverBlock(index);
    fireEvent.click(getAddButton(), { altKey: options?.altKey ?? false });
    return screen.findByTestId("block-insert-menu");
  };

  return { editor, container, hoverBlock, openMenu };
};

const getBlockTypes = (editor: TiptapEditor) =>
  editor.getJSON().content.map((block) => block.type);

const getBlockTexts = (editor: TiptapEditor) => {
  const texts: string[] = [];
  editor.state.doc.forEach((block) => texts.push(block.textContent));
  return texts;
};

const getAddButton = () => screen.getByRole("button", { name: "Add a block" });
const queryAddButton = () =>
  screen.queryByRole("button", { name: "Add a block" });

describe("BlockInsertMenu", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("shows the button only while the pointer is over the editor", async () => {
    const { container, hoverBlock } = await setup();
    expect(queryAddButton()).not.toBeInTheDocument();

    hoverBlock(1);
    expect(getAddButton()).toBeInTheDocument();
    expect(getAddButton()).toHaveAttribute("aria-expanded", "false");

    fireEvent.mouseLeave(container);
    expect(queryAddButton()).not.toBeInTheDocument();
  });

  it("puts the button at the first line of the hovered block", async () => {
    const { editor, hoverBlock } = await setup();
    jest.spyOn(editor.view, "coordsAtPos").mockImplementation((pos) => ({
      top: pos,
      bottom: pos,
      left: 0,
      right: 0,
    }));

    hoverBlock(0);
    expect(screen.getByTestId("block-insert-gutter")).toHaveStyle({
      top: "1px",
    });

    hoverBlock(2);
    expect(screen.getByTestId("block-insert-gutter")).toHaveStyle({
      top: "11px",
    });
  });

  it("does not show the button when the editor is read-only", async () => {
    const { hoverBlock } = await setup({ editable: false });

    hoverBlock(1);

    expect(queryAddButton()).not.toBeInTheDocument();
  });

  it("does not show the button when the host did not ask for it", async () => {
    const { hoverBlock } = await setup({ withBlockInsertMenu: false });

    hoverBlock(1);

    expect(queryAddButton()).not.toBeInTheDocument();
  });

  it("hides the button while a mouse button is pressed", async () => {
    const { container, hoverBlock } = await setup();
    hoverBlock(1);

    fireEvent.mouseMove(container, { clientY: getBlockTop(1) + 1, buttons: 1 });

    expect(queryAddButton()).not.toBeInTheDocument();
  });

  it("hides the button when the document changes", async () => {
    const { editor, hoverBlock } = await setup();
    hoverBlock(1);

    act(() => {
      editor.commands.insertContentAt(1, "x");
    });

    await waitFor(() => expect(queryAddButton()).not.toBeInTheDocument());
  });

  it("offers the commands of the slash menu and does not change the document before a pick", async () => {
    const { editor, openMenu } = await setup();

    const menu = await openMenu(1);

    expect(getAddButton()).toHaveAttribute("aria-expanded", "true");
    expect(
      screen.getByRole("textbox", { name: "Search blocks" }),
    ).toHaveFocus();
    for (const name of [
      "Chart",
      "Link",
      "Heading 1",
      "Heading 2",
      "Heading 3",
      "Bullet list",
      "Numbered list",
      "Quote",
      "Code block",
    ]) {
      expect(within(menu).getByRole("option", { name })).toBeInTheDocument();
    }
    expect(getBlockTexts(editor)).toEqual(["One", "Two", "Three"]);
  });

  it("adds the picked block below the hovered block and closes the menu", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(1);

    await userEvent.click(within(menu).getByRole("option", { name: "Quote" }));

    expect(getBlockTypes(editor)).toEqual([
      "paragraph",
      "paragraph",
      "blockquote",
      "paragraph",
    ]);
    expect(getBlockTexts(editor)).toEqual(["One", "Two", "", "Three"]);
    expect(editor.state.selection.$from.index(0)).toBe(2);
    await waitFor(() =>
      expect(screen.queryByTestId("block-insert-menu")).not.toBeInTheDocument(),
    );
  });

  it("adds the picked block above the hovered block on an Alt-click", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(1, { altKey: true });

    await userEvent.click(
      within(menu).getByRole("option", { name: "Heading 2" }),
    );

    expect(getBlockTypes(editor)).toEqual([
      "paragraph",
      "heading",
      "paragraph",
      "paragraph",
    ]);
    expect(getBlockTexts(editor)).toEqual(["One", "", "Two", "Three"]);
  });

  it("adds the picked block below the last block", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(2);

    await userEvent.click(
      within(menu).getByRole("option", { name: "Code block" }),
    );

    expect(getBlockTypes(editor).slice(0, 4)).toEqual([
      "paragraph",
      "paragraph",
      "paragraph",
      "codeBlock",
    ]);
  });

  it("removes the added block with one undo step", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(0);
    await userEvent.click(
      within(menu).getByRole("option", { name: "Heading 1" }),
    );
    expect(getBlockTexts(editor)).toEqual(["One", "", "Two", "Three"]);

    // The node views render again in a later task
    await act(async () => {
      editor.commands.undo();
    });

    expect(getBlockTexts(editor)).toEqual(["One", "Two", "Three"]);
  });

  it("filters the commands with the search text and picks with the keyboard", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(0);

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search blocks" }),
      "numbered",
    );

    expect(
      within(menu).getByRole("option", { name: "Numbered list" }),
    ).toBeInTheDocument();
    expect(
      within(menu).queryByRole("option", { name: "Quote" }),
    ).not.toBeInTheDocument();

    await userEvent.keyboard("{Enter}");

    expect(getBlockTypes(editor)).toEqual([
      "paragraph",
      "orderedList",
      "paragraph",
      "paragraph",
    ]);
  });

  it.each([
    { alias: "h3", label: "Heading 3" },
    { alias: "ul", label: "Bullet list" },
    { alias: "ol", label: "Numbered list" },
  ])("finds $label with the alias $alias", async ({ alias, label }) => {
    const { openMenu } = await setup();
    const menu = await openMenu(0);

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search blocks" }),
      alias,
    );

    expect(
      within(menu)
        .getAllByRole("option")
        .map((option) => option.getAttribute("aria-label")),
    ).toEqual([label]);
  });

  it("adds a chart from the chart picker of the menu", async () => {
    const { editor, openMenu } = await setup();
    const menu = await openMenu(0);

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search blocks" }),
      "cha",
    );
    await userEvent.click(within(menu).getByRole("option", { name: "Chart" }));

    expect(screen.getByRole("textbox", { name: "Search blocks" })).toHaveValue(
      "",
    );
    expect(getBlockTexts(editor)).toEqual(["One", "Two", "Three"]);

    await userEvent.click(await within(menu).findByText("Recent Card"));

    expect(getBlockTypes(editor)).toEqual([
      "paragraph",
      "resizeNode",
      "paragraph",
      "paragraph",
    ]);
    expect(editor.getJSON().content[1].content).toEqual([
      expect.objectContaining({
        type: "cardEmbed",
        attrs: expect.objectContaining({ id: RECENT_CARD.id }),
      }),
    ]);
  });

  it("closes the menu on Escape, returns the focus to the button and changes nothing", async () => {
    const { editor, openMenu } = await setup();
    await openMenu(1);

    await userEvent.keyboard("{Escape}");

    await waitFor(() =>
      expect(screen.queryByTestId("block-insert-menu")).not.toBeInTheDocument(),
    );
    expect(getAddButton()).toHaveFocus();
    expect(getBlockTexts(editor)).toEqual(["One", "Two", "Three"]);
  });
});
