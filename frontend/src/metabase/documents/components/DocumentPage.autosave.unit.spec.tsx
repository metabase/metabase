import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupMockIntersectionObserver } from "__support__/intersection-observer";
import {
  setupAdhocQueryEndpoint,
  setupAdhocQueryMetadataEndpoint,
  setupBookmarksEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupCommentEndpoints,
  setupEntityRevisionsEndpoint,
  setupLibraryEndpoints,
  setupPersistentDocumentEndpoints,
  setupRecentViewsEndpoints,
  setupTimelinesEndpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Document, DocumentContent } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockDataset,
  createMockDocument,
  createMockDocumentContent,
  createMockRevision,
  createMockUser,
} from "metabase-types/api/mocks";
import { isRecord } from "metabase-types/guards";

import {
  type DocumentBackupInput,
  type DocumentBackupKey,
  createDocumentBackupStore,
} from "../autosave/backup-store";
import { DocumentPageOuter } from "../routes";

registerVisualizations();

const DOCUMENT_ID = 1;
const ORIGINAL_TEXT = "Original content";
const BACKUP_TEXT = "Text from the backup";

const createContent = (text: string): DocumentContent =>
  createMockDocumentContent({
    content: [
      {
        type: "paragraph",
        attrs: { _id: "1" },
        content: [{ type: "text", text }],
      },
    ],
  });

const CURRENT_USER = createMockUser({ id: 1 });

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
  can_write: true,
});

const DOCUMENT = createMockDocument({
  id: DOCUMENT_ID,
  name: "Test Document",
  can_write: true,
  collection_id: null,
  updated_at: "2025-01-10T10:00:00Z",
  document: createContent(ORIGINAL_TEXT),
});

const createBackupInput = (
  opts: Partial<DocumentBackupInput> = {},
): DocumentBackupInput => ({
  sessionId: "earlier-session",
  title: "Title from the backup",
  baseUpdatedAt: DOCUMENT.updated_at,
  body: {
    document: createContent(BACKUP_TEXT),
    draftCards: {},
    draftCardOriginalIds: {},
  },
  ...opts,
});

const DRAFT_CARD_ID = -1;
const DRAFT_CARD_SOURCE_ID = 7;
const DRAFT_CARD = createMockCard({
  id: DRAFT_CARD_ID,
  name: "Unsaved chart",
  display: "table",
});

const BACKUP_WITH_DRAFT_CARD = createBackupInput({
  body: {
    document: createMockDocumentContent({
      content: [
        {
          type: "resizeNode",
          attrs: { height: 350, minHeight: 280, _id: "resize" },
          content: [
            {
              type: "cardEmbed",
              attrs: { id: DRAFT_CARD_ID, name: null, _id: "card" },
            },
          ],
        },
        {
          type: "paragraph",
          attrs: { _id: "1" },
          content: [{ type: "text", text: BACKUP_TEXT }],
        },
      ],
    }),
    draftCards: { [DRAFT_CARD_ID]: DRAFT_CARD },
    draftCardOriginalIds: { [DRAFT_CARD_ID]: DRAFT_CARD_SOURCE_ID },
  },
});

const getBackupStore = () =>
  createDocumentBackupStore({ userId: CURRENT_USER.id });

const getStoredBackup = (documentKey: DocumentBackupKey = DOCUMENT_ID) =>
  getBackupStore().read(documentKey);

const getStoredText = (documentKey?: DocumentBackupKey) =>
  JSON.stringify(getStoredBackup(documentKey)?.body.document);

interface SetupOpts {
  initialRoute?: string;
  document?: Document;
  storedBackups?: Partial<Record<DocumentBackupKey, DocumentBackupInput>>;
}

const setup = ({
  initialRoute = `/document/${DOCUMENT_ID}`,
  document = DOCUMENT,
  storedBackups = {},
}: SetupOpts = {}) => {
  const backupStore = getBackupStore();
  if (storedBackups.new) {
    backupStore.write("new", storedBackups.new);
  }
  const savedDocumentBackup = storedBackups[DOCUMENT_ID];
  if (savedDocumentBackup) {
    backupStore.write(DOCUMENT_ID, savedDocumentBackup);
  }

  setupLibraryEndpoints();
  setupBookmarksEndpoints([]);
  setupTimelinesEndpoints([]);
  setupUsersEndpoints([CURRENT_USER]);
  setupRecentViewsEndpoints([]);
  setupCollectionsEndpoints({
    collections: [],
    rootCollection: ROOT_COLLECTION,
  });
  setupCollectionByIdEndpoint({ collections: [ROOT_COLLECTION] });
  setupCollectionItemsEndpoint({
    collection: ROOT_COLLECTION,
    collectionItems: [],
  });
  setupCommentEndpoints([], {
    target_type: "document",
    target_id: document.id,
  });
  setupPersistentDocumentEndpoints(document);
  setupAdhocQueryMetadataEndpoint(createMockCardQueryMetadata());
  setupAdhocQueryEndpoint(createMockDataset());
  setupEntityRevisionsEndpoint("document", document.id, [
    createMockRevision({ id: 1, timestamp: document.updated_at }),
  ]);

  return renderWithProviders(
    <Route path="/document/:documentId" element={<DocumentPageOuter />} />,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: createMockState({ currentUser: CURRENT_USER }),
    },
  );
};

const getTitleInput = () =>
  screen.getByRole("textbox", { name: "Document Title" });

const getDocumentContent = () => screen.getByTestId("document-content");

const waitForContent = async (text: string) => {
  await waitFor(() => expect(getDocumentContent()).toHaveTextContent(text));
};

const typeInEditor = async (text: string) => {
  const editor = within(
    await screen.findByTestId("document-content"),
  ).getByRole("textbox");
  await userEvent.type(editor, text);
};

const hidePage = () => act(() => window.dispatchEvent(new Event("pagehide")));

const openMoreOptions = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: "More options" }),
  );
};

const RESTORE_ITEM = { name: /Restore edits/ };

const expectNoRestoreItem = async () => {
  await openMoreOptions();
  expect(
    await screen.findByRole("menuitem", { name: /Print/ }),
  ).toBeInTheDocument();
  expect(screen.queryByRole("menuitem", RESTORE_ITEM)).not.toBeInTheDocument();
};

const askToRestore = async () => {
  await openMoreOptions();
  await userEvent.click(await screen.findByRole("menuitem", RESTORE_ITEM));
  return screen.findByRole("dialog", { name: "Restore edits?" });
};

const getPutCalls = () =>
  fetchMock.callHistory.calls(`path:/api/document/${DOCUMENT_ID}`, {
    method: "PUT",
  });

describe("DocumentPage backup of unsaved edits", () => {
  setupMockIntersectionObserver();

  beforeEach(() => {
    localStorage.clear();
  });

  it("does not offer to restore edits when there is no backup", async () => {
    setup();
    await waitForContent(ORIGINAL_TEXT);

    await expectNoRestoreItem();
    expect(getStoredBackup()).toBeNull();
  });

  it("stores unsaved changes when the page is hidden, and does not offer them in the session that made them", async () => {
    setup();
    await waitForContent(ORIGINAL_TEXT);
    await typeInEditor("Changed");
    expect(getStoredBackup()).toBeNull();

    hidePage();

    expect(getStoredBackup()).toMatchObject({
      title: "Test Document",
      baseUpdatedAt: DOCUMENT.updated_at,
    });
    expect(getStoredText()).toContain("Changed");
    await expectNoRestoreItem();
  });

  it("stores unsaved changes when the user leaves the page", async () => {
    const { unmount } = setup();
    await waitForContent(ORIGINAL_TEXT);
    await userEvent.type(getTitleInput(), " renamed");
    await typeInEditor("Changed");

    unmount();

    expect(getStoredBackup()).toMatchObject({ title: "Test Document renamed" });
    expect(getStoredText()).toContain("Changed");
  });

  it("stores nothing when the user leaves a document without changes", async () => {
    const { unmount } = setup();
    await waitForContent(ORIGINAL_TEXT);

    hidePage();
    unmount();

    expect(getStoredBackup()).toBeNull();
  });

  it("deletes the backup when the document is saved", async () => {
    setup();
    await waitForContent(ORIGINAL_TEXT);
    await typeInEditor("Changed");
    hidePage();
    expect(getStoredBackup()).not.toBeNull();

    await userEvent.click(await screen.findByRole("button", { name: "Save" }));

    await waitFor(() => expect(getPutCalls()).toHaveLength(1));
    await waitFor(() => expect(getStoredBackup()).toBeNull());
  });

  it("does not restore a backup by itself, and keeps it when the user cancels", async () => {
    setup({ storedBackups: { [DOCUMENT_ID]: createBackupInput() } });
    await waitForContent(ORIGINAL_TEXT);
    expect(getDocumentContent()).not.toHaveTextContent(BACKUP_TEXT);
    expect(getTitleInput()).toHaveValue("Test Document");

    const dialog = await askToRestore();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    expect(getDocumentContent()).toHaveTextContent(ORIGINAL_TEXT);
    expect(getStoredText()).toContain(BACKUP_TEXT);
  });

  it("restores a backup as unsaved changes on confirmation, and keeps the backup", async () => {
    setup({ storedBackups: { [DOCUMENT_ID]: createBackupInput() } });
    await waitForContent(ORIGINAL_TEXT);
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();

    const dialog = await askToRestore();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Restore" }),
    );

    await waitForContent(BACKUP_TEXT);
    expect(getDocumentContent()).not.toHaveTextContent(ORIGINAL_TEXT);
    expect(getTitleInput()).toHaveValue("Title from the backup");
    expect(
      await screen.findByRole("button", { name: "Save" }),
    ).toBeInTheDocument();
    expect(getPutCalls()).toHaveLength(0);
    expect(getStoredText()).toContain(BACKUP_TEXT);
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    await expectNoRestoreItem();
  });

  it("deletes a backup that was made against another save of the document", async () => {
    setup({
      storedBackups: {
        [DOCUMENT_ID]: createBackupInput({
          baseUpdatedAt: "2025-01-09T10:00:00Z",
        }),
      },
    });
    await waitForContent(ORIGINAL_TEXT);

    await waitFor(() => expect(getStoredBackup()).toBeNull());
    await expectNoRestoreItem();
  });

  it("replaces the backup of an earlier session when the user changes the document", async () => {
    setup({ storedBackups: { [DOCUMENT_ID]: createBackupInput() } });
    await waitForContent(ORIGINAL_TEXT);
    await typeInEditor("Changed");

    hidePage();

    expect(getStoredText()).toContain("Changed");
    expect(getStoredText()).not.toContain(BACKUP_TEXT);
    await expectNoRestoreItem();
  });

  it("restores an unsaved chart of a backup, and saves it with the document", async () => {
    setup({ storedBackups: { [DOCUMENT_ID]: BACKUP_WITH_DRAFT_CARD } });
    await waitForContent(ORIGINAL_TEXT);

    const dialog = await askToRestore();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Restore" }),
    );

    await waitForContent(BACKUP_TEXT);
    expect(await screen.findByText("Unsaved chart")).toBeInTheDocument();

    await userEvent.click(await screen.findByRole("button", { name: "Save" }));
    await waitFor(() => expect(getPutCalls()).toHaveLength(1));

    const call = fetchMock.callHistory.lastCall(
      `path:/api/document/${DOCUMENT_ID}`,
      { method: "PUT" },
    );
    const body: unknown = JSON.parse(String(call?.options.body));
    if (!isRecord(body) || !isRecord(body.cards)) {
      throw new Error("The save request has no cards");
    }
    const cards = Object.entries(body.cards);
    expect(cards).toHaveLength(1);
    const [[cardId, card]] = cards;
    expect(Number(cardId)).toBeLessThan(0);
    expect(card).toMatchObject({
      name: "Unsaved chart",
      source_card_id: DRAFT_CARD_SOURCE_ID,
    });
    expect(JSON.stringify(body.document)).toContain(`"id":${cardId},`);
  });

  it("keeps the backup of a new document apart from the backups of saved documents", async () => {
    setup({
      initialRoute: "/document/new",
      storedBackups: {
        [DOCUMENT_ID]: createBackupInput(),
        new: createBackupInput({ baseUpdatedAt: null }),
      },
    });

    const dialog = await askToRestore();
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Restore" }),
    );

    await waitForContent(BACKUP_TEXT);
    expect(getStoredBackup("new")).toMatchObject({ baseUpdatedAt: null });
    expect(getStoredText(DOCUMENT_ID)).toContain(BACKUP_TEXT);
  });
});
