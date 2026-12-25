import userEvent from "@testing-library/user-event";

import { setupMockIntersectionObserver } from "__support__/intersection-observer";
import {
  setupBookmarksEndpoints,
  setupCommentEndpoints,
  setupDocumentEndpoints,
  setupTimelinesEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import { checkNotNull } from "metabase/utils/types";
import type { Comment, DocumentContent } from "metabase-types/api";
import {
  createMockDocument,
  createMockDocumentContent,
} from "metabase-types/api/mocks";
import { createMockComment } from "metabase-types/api/mocks/comment";

import { DocumentPage } from "./DocumentPage";
import { getBlockTop, mockBlockLayout } from "./Editor/BlockGutter/test-utils";

// CSS modules resolve to an empty object in Jest. Give the menu its real
// class names so the tests can tell a shown menu from a hidden one.
jest.mock("./Editor/CommentsMenu/CommentsMenu.module.css", () => ({
  commentsMenu: "commentsMenu",
  visible: "visible",
}));

const SITE_URL = "https://metabase.example.com";
const DOCUMENT_ID = 1;

const CONTENT: DocumentContent["content"] = [
  {
    type: "heading",
    attrs: { level: 1, _id: "heading-block-1" },
    content: [{ type: "text", text: "First Heading" }],
  },
  {
    type: "paragraph",
    attrs: { _id: "paragraph-block-1" },
    content: [{ type: "text", text: "Some content here" }],
  },
  {
    type: "heading",
    attrs: { level: 2, _id: "heading-block-2" },
    content: [{ type: "text", text: "Second Heading" }],
  },
];

const BLOCK_TEXTS = ["First Heading", "Some content here", "Second Heading"];
const FIRST_HEADING_INDEX = 0;
const PARAGRAPH_INDEX = 1;
const SECOND_HEADING_INDEX = 2;

interface SetupOpts {
  comments?: Comment[];
  canWrite?: boolean;
}

describe("document block menus", () => {
  const { setAllIntersecting } = setupMockIntersectionObserver();

  afterEach(() => {
    jest.restoreAllMocks();
  });

  async function setup({ comments = [], canWrite = true }: SetupOpts = {}) {
    mockSettings({ "site-url": SITE_URL });
    setupBookmarksEndpoints([]);
    setupDocumentEndpoints(
      createMockDocument({
        id: DOCUMENT_ID,
        can_write: canWrite,
        document: createMockDocumentContent({ content: CONTENT }),
      }),
    );
    setupCommentEndpoints(comments, {
      target_type: "document",
      target_id: DOCUMENT_ID,
    });
    setupTimelinesEndpoints([]);

    renderWithProviders(
      <Route path="/document/:documentId" element={<DocumentPage />} />,
      { withRouter: true, initialRoute: `/document/${DOCUMENT_ID}` },
    );

    const content = await screen.findByTestId("document-content");
    await within(content).findByRole("heading", { name: "First Heading" });
    setAllIntersecting(true);

    // One comments menu per block.
    await waitFor(() =>
      expect(screen.getAllByTestId("comments-menu")).toHaveLength(3),
    );
    mockBlockLayout();

    /** Moves the pointer to the top-level block at `index` */
    const hoverBlock = (index: number) =>
      userEvent.pointer({
        target: within(content).getByText(BLOCK_TEXTS[index]),
        coords: { clientY: getBlockTop(index) + 1 },
      });

    return { content, hoverBlock };
  }

  const queryCopyLinkButton = () =>
    screen.queryByRole("button", { name: /copy link/i });

  function getVisibleMenus(testId: string) {
    return screen
      .getAllByTestId(testId)
      .filter((menu) => menu.classList.contains("visible"));
  }

  it("shows the copy link and comments menus of a hovered block", async () => {
    const { hoverBlock } = await setup();

    expect(queryCopyLinkButton()).not.toBeInTheDocument();
    expect(getVisibleMenus("comments-menu")).toHaveLength(0);

    await hoverBlock(FIRST_HEADING_INDEX);

    expect(queryCopyLinkButton()).toBeInTheDocument();

    const [commentsMenu] = getVisibleMenus("comments-menu");
    expect(getVisibleMenus("comments-menu")).toHaveLength(1);
    expect(
      within(commentsMenu).getByRole("link", { name: /comments/i }),
    ).toHaveAttribute(
      "href",
      `/document/${DOCUMENT_ID}/comments/heading-block-1`,
    );
  });

  it("copies the anchor URL of the hovered heading", async () => {
    const { hoverBlock } = await setup();

    // Hover the second heading, so a menu that ignores hover copies the wrong URL
    await hoverBlock(SECOND_HEADING_INDEX);
    const writeText = jest.spyOn(navigator.clipboard, "writeText");

    await userEvent.pointer({
      keys: "[MouseLeft]",
      target: checkNotNull(queryCopyLinkButton()),
      coords: { clientY: getBlockTop(SECOND_HEADING_INDEX) + 1 },
    });

    expect(writeText).toHaveBeenCalledWith(
      `${SITE_URL}/document/${DOCUMENT_ID}-test-document#heading-block-2`,
    );
    expect(await screen.findByText("Copied!")).toBeInTheDocument();
  });

  it("shows the copy link only for a heading", async () => {
    const { hoverBlock } = await setup();

    await hoverBlock(PARAGRAPH_INDEX);

    expect(
      screen.getByRole("button", { name: "Add a block" }),
    ).toBeInTheDocument();
    expect(queryCopyLinkButton()).not.toBeInTheDocument();
  });

  it("shows the copy link and the add button of a heading in one gutter", async () => {
    const { hoverBlock } = await setup();

    await hoverBlock(FIRST_HEADING_INDEX);

    const gutter = within(screen.getByTestId("block-gutter"));
    expect(gutter.getByRole("button", { name: "Add a block" })).toBeVisible();
    expect(gutter.getByRole("button", { name: /copy link/i })).toBeVisible();
  });

  it("shows the copy link without the add button in a read-only document", async () => {
    const { hoverBlock } = await setup({ canWrite: false });

    await hoverBlock(FIRST_HEADING_INDEX);

    expect(queryCopyLinkButton()).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Add a block" }),
    ).not.toBeInTheDocument();
  });

  it("shows the unresolved comments count of a block on its comments menu without hover", async () => {
    const deleted = { deleted_at: "2024-01-02T00:00:00Z" };
    const resolved = { is_resolved: true };
    const comment = (opts: Partial<Comment>) =>
      createMockComment({
        target_type: "document",
        target_id: DOCUMENT_ID,
        child_target_id: "paragraph-block-1",
        ...opts,
      });

    await setup({
      comments: [
        // thread with the 1st comment deleted: 2
        comment({ id: 1, ...deleted }),
        comment({ id: 2, parent_comment_id: 1 }),
        comment({ id: 3, parent_comment_id: 1 }),
        // thread with the 2nd comment deleted: 2
        comment({ id: 4 }),
        comment({ id: 5, parent_comment_id: 4, ...deleted }),
        comment({ id: 6, parent_comment_id: 4 }),
        // resolved thread: 0
        comment({ id: 7, ...resolved }),
        comment({ id: 8, parent_comment_id: 7 }),
        // thread with all comments deleted: 0
        comment({ id: 9, ...deleted }),
        comment({ id: 10, parent_comment_id: 9, ...deleted }),
      ],
    });

    await waitFor(() =>
      expect(getVisibleMenus("comments-menu")).toHaveLength(1),
    );
    const [commentsMenu] = getVisibleMenus("comments-menu");
    const link = within(commentsMenu).getByRole("link", { name: /comments/i });
    expect(link).toHaveAttribute(
      "href",
      `/document/${DOCUMENT_ID}/comments/paragraph-block-1`,
    );
    expect(link).toHaveTextContent("4");
  });
});
