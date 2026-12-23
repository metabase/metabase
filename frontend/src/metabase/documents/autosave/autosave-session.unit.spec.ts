import type { DocumentContent } from "metabase-types/api";

import {
  AUTOSAVE_DELAY_MS,
  type DocumentDraftState,
  createDocumentAutosaveSession,
} from "./autosave-session";
import { createDocumentBackupStore } from "./backup-store";

const DOCUMENT_ID = 1;
const BASE_UPDATED_AT = "2025-01-01T00:00:00Z";

const createBody = (text: string) => {
  const document: DocumentContent = {
    type: "doc",
    content: [{ type: "paragraph", content: [{ type: "text", text }] }],
  };
  return { document, draftCards: {}, draftCardOriginalIds: {} };
};

const dirty = (text: string, title = "Title"): DocumentDraftState => ({
  status: "dirty",
  draft: { title, baseUpdatedAt: BASE_UPDATED_AT, body: createBody(text) },
});

const setup = () => {
  const store = createDocumentBackupStore({ userId: 1 });
  let nextId = 1;
  const session = createDocumentAutosaveSession({
    store,
    documentKey: DOCUMENT_ID,
    createId: () => `session-${nextId++}`,
  });
  const editor: { state: DocumentDraftState } = {
    state: { status: "clean" },
  };
  session.setDraftSource(() => editor.state);

  /** Changes the editor in the way a user does. */
  const edit = (state: DocumentDraftState) => {
    editor.state = state;
    session.notifyChange();
  };
  const getStoredBackup = () => store.read(DOCUMENT_ID);
  const getStoredText = () =>
    getStoredBackup()?.body.document.content?.[0].content?.[0].text;
  /** Stores a backup in the way an earlier session did. */
  const storeEarlierBackup = (text: string) =>
    store.write(DOCUMENT_ID, {
      sessionId: "earlier-session",
      title: "Title",
      baseUpdatedAt: BASE_UPDATED_AT,
      body: createBody(text),
    });

  return {
    store,
    session,
    editor,
    edit,
    getStoredBackup,
    getStoredText,
    storeEarlierBackup,
  };
};

describe("document autosave session", () => {
  beforeEach(() => {
    localStorage.clear();
    jest.useFakeTimers();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("writes the backup after the delay, not before", () => {
    const { session, edit, getStoredBackup } = setup();

    edit(dirty("Changed", "My title"));
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS - 1);
    expect(getStoredBackup()).toBeNull();

    jest.advanceTimersByTime(1);
    expect(getStoredBackup()).toMatchObject({
      sessionId: session.getId(),
      title: "My title",
      baseUpdatedAt: BASE_UPDATED_AT,
      body: createBody("Changed"),
    });
  });

  it("replaces the backup on each write", () => {
    const { edit, getStoredText } = setup();

    edit(dirty("First"));
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);
    edit(dirty("Second"));
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);

    expect(getStoredText()).toBe("Second");
  });

  it("writes immediately on flush", () => {
    const { session, edit, getStoredText } = setup();

    edit(dirty("Changed"));
    session.flush();

    expect(getStoredText()).toBe("Changed");
  });

  it("writes nothing on flush when the user changed nothing", () => {
    const { session, editor, getStoredBackup } = setup();
    editor.state = dirty("Not from the user");

    session.flush();
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);

    expect(getStoredBackup()).toBeNull();
  });

  it("deletes its backup when the editor is clean again", () => {
    const { edit, getStoredBackup } = setup();
    edit(dirty("Changed"));
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);

    edit({ status: "clean" });
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);

    expect(getStoredBackup()).toBeNull();
  });

  it("keeps the backup of an earlier session while the editor is clean", () => {
    const { session, edit, getStoredText, storeEarlierBackup } = setup();
    storeEarlierBackup("Earlier");

    edit({ status: "clean" });
    session.flush();

    expect(getStoredText()).toBe("Earlier");
  });

  it("replaces the backup of an earlier session when the user changes the document", () => {
    const { session, edit, getStoredText, storeEarlierBackup } = setup();
    storeEarlierBackup("Earlier");

    edit(dirty("Changed"));
    session.flush();

    expect(getStoredText()).toBe("Changed");
  });

  it("keeps the change pending while the editor is unavailable", () => {
    const { session, editor, edit, getStoredBackup, getStoredText } = setup();

    edit({ status: "unavailable" });
    session.flush();
    expect(getStoredBackup()).toBeNull();

    editor.state = dirty("Changed");
    session.flush();
    expect(getStoredText()).toBe("Changed");
  });

  it("deletes the backup on discard, also the backup of an earlier session", () => {
    const { session, edit, getStoredBackup, storeEarlierBackup } = setup();
    storeEarlierBackup("Earlier");
    edit(dirty("Changed"));

    session.discard();
    jest.advanceTimersByTime(AUTOSAVE_DELAY_MS);

    expect(getStoredBackup()).toBeNull();
  });

  it("makes an adopted backup its own, and deletes it when the editor is clean again", () => {
    const { session, edit, getStoredBackup, storeEarlierBackup } = setup();
    storeEarlierBackup("Earlier");
    const backup = getStoredBackup();
    if (!backup) {
      throw new Error("The backup is not stored");
    }

    session.adopt(backup);
    expect(getStoredBackup()).toMatchObject({
      sessionId: session.getId(),
      body: createBody("Earlier"),
    });

    edit({ status: "clean" });
    session.flush();
    expect(getStoredBackup()).toBeNull();
  });

  it("writes the pending change on seal, and then starts a new session that does not own the backup", () => {
    const { session, edit, getStoredBackup, getStoredText } = setup();
    const listener = jest.fn();
    session.subscribe(listener);
    const firstId = session.getId();
    edit(dirty("Changed"));

    session.seal();

    expect(getStoredText()).toBe("Changed");
    expect(getStoredBackup()?.sessionId).toBe(firstId);
    expect(session.getId()).not.toBe(firstId);
    expect(listener).toHaveBeenCalledTimes(1);

    edit({ status: "clean" });
    session.flush();
    expect(getStoredText()).toBe("Changed");
  });
});
