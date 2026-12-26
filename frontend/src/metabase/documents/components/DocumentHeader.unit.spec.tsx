import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCommentEndpoints,
  setupPublicLinkRefusalEndpoint,
  setupPublicLinkRefusalEndpointWithError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import {
  PrintContext,
  type PrintContextValue,
} from "metabase/documents/contexts/PrintContext";
import type { Comment, PublicLinkRefusalResponse } from "metabase-types/api";
import {
  createMockDocument,
  createMockPublicLinkRefusal,
  createMockUser,
} from "metabase-types/api/mocks";
import { createMockComment } from "metabase-types/api/mocks/comment";

import { DOCUMENT_TITLE_MAX_LENGTH } from "../constants";

import { DocumentHeader } from "./DocumentHeader";

const PUBLIC_LINK_ALLOWED: PublicLinkRefusalResponse = { refusal: null };

const defaultDocument = createMockDocument({
  creator: createMockUser({ common_name: "John Doe" }),
  updated_at: "2024-01-15T10:30:00Z",
});

const setup = ({
  document = defaultDocument,
  documentTitle = "Test Document",
  isNewDocument = false,
  canWrite = true,
  showSaveButton = false,
  isBookmarked = false,
  isAdmin = false,
  isPublicSharingEnabled = false,
  publicLinkRefusal = PUBLIC_LINK_ALLOWED,
  onTitleChange = jest.fn(),
  onSave = jest.fn(),
  onMove = jest.fn(),
  onDuplicate = jest.fn(),
  onToggleBookmark = jest.fn(),
  onArchive = jest.fn(),
  onShowHistory = jest.fn(),
  canRestoreBackup = false,
  onRestoreBackup = jest.fn(),
  // Unjustified type cast. FIXME
  printContext = undefined as PrintContextValue | undefined,
  comments = new Array<Comment>(),
} = {}) => {
  const props = {
    document,
    documentTitle,
    isNewDocument,
    canWrite,
    showSaveButton,
    isBookmarked,
    onTitleChange,
    onSave,
    onMove,
    onDuplicate,
    onToggleBookmark,
    onArchive,
    onShowHistory,
    canRestoreBackup,
    onRestoreBackup,
  };

  setupCommentEndpoints(comments, {
    target_type: "document",
    target_id: document.id,
  });
  setupPublicLinkRefusalEndpoint(
    { model: "document", id: document.id },
    publicLinkRefusal,
  );

  const header = printContext ? (
    <PrintContext.Provider value={printContext}>
      <DocumentHeader {...props} />
    </PrintContext.Provider>
  ) : (
    <DocumentHeader {...props} />
  );

  renderWithProviders(header, {
    withRouter: true,
    initialRoute: `/document/${defaultDocument.id}-test-document`,
    storeInitialState: {
      currentUser: createMockUser({ is_superuser: isAdmin }),
      settings: {
        // Unjustified type cast. FIXME
        values: {
          "enable-public-sharing": isPublicSharingEnabled,
        } as any,
        loading: false,
      },
    },
  });

  return props;
};

describe("DocumentHeader", () => {
  describe("Title input", () => {
    it("should render document title", () => {
      setup({ documentTitle: "My Document" });
      expect(screen.getByDisplayValue("My Document")).toBeInTheDocument();
    });

    it("should enforce maximum title length", async () => {
      const onTitleChange = jest.fn();
      const longTitle = "a".repeat(DOCUMENT_TITLE_MAX_LENGTH + 10);
      setup({ documentTitle: "", onTitleChange });

      const input = screen.getByLabelText("Document Title");
      await userEvent.type(input, longTitle);

      const lastCall =
        onTitleChange.mock.calls[onTitleChange.mock.calls.length - 1];
      expect(lastCall[0].length).toBeLessThanOrEqual(DOCUMENT_TITLE_MAX_LENGTH);
    });

    it("should be read-only when user cannot write", () => {
      setup({ canWrite: false });
      const input = screen.getByLabelText("Document Title");
      expect(input).toHaveAttribute("readonly");
    });

    it("should have autofocus for new documents", () => {
      setup({ isNewDocument: true });
      const input = screen.getByLabelText("Document Title");
      expect(input).toHaveFocus();
    });
  });

  describe("Metadata", () => {
    it("should show creator name and update time for existing documents", () => {
      setup();
      expect(screen.getByText("John Doe")).toBeInTheDocument();
      expect(screen.getByText("January 15, 2024")).toBeInTheDocument();
    });
  });

  describe("Save button", () => {
    it("should show save button when showSaveButton is true", () => {
      setup({ showSaveButton: true });
      expect(screen.getByRole("button", { name: "Save" })).toBeInTheDocument();
    });

    it("should not show save button when showSaveButton is false", () => {
      setup({ showSaveButton: false });
      expect(
        screen.queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("should call onSave when save button is clicked", async () => {
      const onSave = jest.fn();
      setup({ showSaveButton: true, onSave });

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      expect(onSave).toHaveBeenCalled();
    });
  });

  describe("Public link", () => {
    const routingExplanation =
      /Tenant warehouse has database routing enabled and does not allow anonymous access/;

    const openMenu = () =>
      userEvent.click(screen.getByRole("button", { name: "More options" }));

    it("should offer a public link to an admin when the server allows one", async () => {
      setup({
        isAdmin: true,
        isPublicSharingEnabled: true,
        publicLinkRefusal: PUBLIC_LINK_ALLOWED,
      });
      await openMenu();

      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            "express:/api/public-link-refusal/:model/:id",
          ),
        ).toHaveLength(1),
      );
      await fetchMock.callHistory.flush(true);

      expect(
        await screen.findByRole("menuitem", { name: "Create a public link" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(routingExplanation)).not.toBeInTheDocument();
    });

    it("should offer a public link when the server cannot say whether one is allowed", async () => {
      setup({ isAdmin: true, isPublicSharingEnabled: true });
      setupPublicLinkRefusalEndpointWithError({
        model: "document",
        id: defaultDocument.id,
      });
      await openMenu();
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            "express:/api/public-link-refusal/:model/:id",
          ),
        ).toHaveLength(1),
      );
      await fetchMock.callHistory.flush(true);

      expect(
        screen.getByRole("menuitem", { name: "Create a public link" }),
      ).not.toHaveAttribute("data-disabled");
    });

    it("should offer a public link until the server answers", async () => {
      const { promise, resolve } =
        Promise.withResolvers<PublicLinkRefusalResponse>();
      setup({ isAdmin: true, isPublicSharingEnabled: true });
      setupPublicLinkRefusalEndpoint(
        { model: "document", id: defaultDocument.id },
        promise,
      );
      await openMenu();
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            "express:/api/public-link-refusal/:model/:id",
          ),
        ).toHaveLength(1),
      );

      expect(
        screen.getByRole("menuitem", { name: "Create a public link" }),
      ).not.toHaveAttribute("data-disabled");

      resolve(
        createMockPublicLinkRefusal({ id: 10, name: "Tenant warehouse" }),
      );
      expect(await screen.findByText(routingExplanation)).toBeInTheDocument();
    });

    it("should disable creating a public link when the server refuses one", async () => {
      setup({
        isAdmin: true,
        isPublicSharingEnabled: true,
        publicLinkRefusal: createMockPublicLinkRefusal({
          id: 10,
          name: "Tenant warehouse",
        }),
      });
      await openMenu();

      expect(await screen.findByText(routingExplanation)).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: /Create a public link/ }),
      ).toHaveAttribute("data-disabled", "true");
      expect(
        screen.getByRole("link", { name: "Allow anonymous access" }),
      ).toHaveAttribute("href", "/admin/databases/10");
    });

    it("should leave an existing public link reachable, without asking, where a new one would be refused", async () => {
      setup({
        document: createMockDocument({ public_uuid: "1337bad801" }),
        isAdmin: true,
        isPublicSharingEnabled: true,
        publicLinkRefusal: createMockPublicLinkRefusal({
          id: 10,
          name: "Tenant warehouse",
        }),
      });
      await openMenu();

      expect(
        await screen.findByRole("menuitem", { name: "Public link" }),
      ).toBeInTheDocument();
      expect(screen.queryByText(routingExplanation)).not.toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls(
          "express:/api/public-link-refusal/:model/:id",
        ),
      ).toHaveLength(0);
    });

    it("should point an admin at the setting when public sharing is off site-wide", async () => {
      setup({ isAdmin: true, isPublicSharingEnabled: false });
      await openMenu();

      expect(
        screen.getByRole("menuitem", { name: /Public link/ }),
      ).toHaveAttribute("data-disabled", "true");
      expect(screen.getByRole("link", { name: "Enable" })).toHaveAttribute(
        "href",
        "/admin/settings/public-sharing",
      );
    });

    it("should show nothing to a non-admin", async () => {
      setup({ isAdmin: false, isPublicSharingEnabled: true });
      await openMenu();

      expect(screen.queryByText(/public link/i)).not.toBeInTheDocument();
    });
  });

  describe("Menu actions", () => {
    it("should show the print option", async () => {
      const originalPrint = window.print;
      window.print = jest.fn();

      setup();

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Print Document"));
      await waitFor(() => expect(window.print).toHaveBeenCalled());

      window.print = originalPrint;
    });

    it("should close the menu before opening the print dialog", async () => {
      const originalPrint = window.print;
      let menuExpandedAtPrintTime: string | null = null;
      window.print = jest.fn(() => {
        menuExpandedAtPrintTime = screen
          .getByLabelText("More options")
          .getAttribute("aria-expanded");
      });

      setup();

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Print Document"));
      await waitFor(() => expect(window.print).toHaveBeenCalled());

      // The menu must already be closed when window.print() blocks the
      // renderer, so no stale spinner frame is shown while the dialog is
      // open or after it closes.
      expect(menuExpandedAtPrintTime).toBe("false");

      window.print = originalPrint;
    });

    it("should disable the print option only while preparing for print", async () => {
      const originalPrint = window.print;
      window.print = jest.fn();
      let resolvePrepare: () => void = () => {};
      const prepareForPrint = jest.fn(
        () =>
          new Promise<void>((resolve) => {
            resolvePrepare = resolve;
          }),
      );

      setup({ printContext: { isPrinting: false, prepareForPrint } });

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Print Document"));

      // Preparation is in progress: the item is disabled with a spinner.
      expect(
        screen.getByRole("menuitem", { name: /Print Document/ }),
      ).toBeDisabled();
      expect(window.print).not.toHaveBeenCalled();

      resolvePrepare();

      // Once preparation resolves, the menu closes and printing starts.
      await waitFor(() => expect(window.print).toHaveBeenCalled());
      expect(
        screen.queryByRole("menuitem", { name: /Print Document/ }),
      ).not.toBeInTheDocument();

      window.print = originalPrint;
    });

    it("should show bookmark option", async () => {
      setup({ isNewDocument: false, isBookmarked: false });
      await userEvent.click(screen.getByLabelText("More options"));
      expect(screen.getByText("Bookmark")).toBeInTheDocument();
    });

    it("should show remove bookmark option when bookmarked", async () => {
      setup({ isNewDocument: false, isBookmarked: true });
      await userEvent.click(screen.getByLabelText("More options"));
      expect(screen.getByText("Remove from Bookmarks")).toBeInTheDocument();
    });

    it("should call onToggleBookmark when bookmark is clicked", async () => {
      const onToggleBookmark = jest.fn();
      setup({ isNewDocument: false, onToggleBookmark });

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Bookmark"));
      expect(onToggleBookmark).toHaveBeenCalled();
    });

    it("should show move and archive options when user can write", async () => {
      setup({ isNewDocument: false, canWrite: true });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.getByText("Move")).toBeInTheDocument();
      expect(screen.getByText("Move to trash")).toBeInTheDocument();

      expect(screen.getByText("Duplicate")).toBeInTheDocument();
    });

    it("should not show move and archive options when user cannot write", async () => {
      setup({ isNewDocument: false, canWrite: false });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.queryByText("Move")).not.toBeInTheDocument();
      expect(screen.queryByText("Move to trash")).not.toBeInTheDocument();

      // User can still duplicate the document
      expect(screen.getByText("Duplicate")).toBeInTheDocument();
    });

    it("should call onMove when move is clicked", async () => {
      const onMove = jest.fn();
      setup({ isNewDocument: false, canWrite: true, onMove });

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Move"));
      expect(onMove).toHaveBeenCalled();
    });

    it("should call onArchive when archive is clicked", async () => {
      const onArchive = jest.fn();
      setup({ isNewDocument: false, canWrite: true, onArchive });

      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Move to trash"));
      expect(onArchive).toHaveBeenCalled();
    });

    it("should not show saved document options for new documents", async () => {
      setup({ isNewDocument: true });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.queryByText("Move")).not.toBeInTheDocument();
      expect(screen.queryByText("Duplicate")).not.toBeInTheDocument();
      expect(screen.queryByText("Bookmark")).not.toBeInTheDocument();
      expect(screen.queryByText("Move to trash")).not.toBeInTheDocument();
    });

    it("should not offer to restore edits when there is no backup", async () => {
      setup({ canRestoreBackup: false });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.queryByText("Restore edits")).not.toBeInTheDocument();
    });

    it("should not offer to restore edits when user cannot write", async () => {
      setup({ canRestoreBackup: true, canWrite: false });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.queryByText("Restore edits")).not.toBeInTheDocument();
    });

    it("should ask to restore the edits of a saved document", async () => {
      const { onRestoreBackup } = setup({ canRestoreBackup: true });
      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Restore edits"));

      expect(onRestoreBackup).toHaveBeenCalledTimes(1);
    });

    it("should offer to restore the edits of a new document", async () => {
      setup({ canRestoreBackup: true, isNewDocument: true });
      await userEvent.click(screen.getByLabelText("More options"));

      expect(screen.getByText("Restore edits")).toBeInTheDocument();
    });

    it("should not be present when document is archived", () => {
      setup({
        document: { ...defaultDocument, archived: true },
      });
      expect(screen.queryByLabelText("More options")).not.toBeInTheDocument();
    });

    it("should call onDuplicate when duplicate is clicked", async () => {
      const onDuplicate = jest.fn();
      setup({
        isNewDocument: false,
        documentTitle: "Test Document",
        onDuplicate,
      });
      await userEvent.click(screen.getByLabelText("More options"));
      await userEvent.click(screen.getByText("Duplicate"));
      expect(onDuplicate).toHaveBeenCalled();
    });
  });

  describe("All comments link", () => {
    it("should be shown when all comments of the document are resolved", async () => {
      setup({
        comments: [
          createMockComment({
            target_id: defaultDocument.id,
            is_resolved: true,
          }),
        ],
      });
      expect(
        await screen.findByRole("link", { name: "Show all comments" }),
      ).toHaveAttribute(
        "href",
        `/document/${defaultDocument.id}-test-document/comments/all`,
      );
    });
  });
});
