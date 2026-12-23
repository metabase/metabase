import * as Yup from "yup";

import { renderHookWithProviders } from "__support__/ui";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import {
  type SkeletonMemoryStore,
  writeSkeletonMemory,
} from "metabase/utils/skeleton-memory";
import type { User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { useSkeletonMemory } from "./hooks";

const layoutSchema = Yup.object({ rows: Yup.number().required() });

type Layout = Yup.InferType<typeof layoutSchema>;

const STORE: SkeletonMemoryStore<Layout> = {
  name: "test-layouts",
  maxEntries: 10,
  schema: layoutSchema,
};

const USER = createMockUser({ id: 1 });
const OTHER_USER = createMockUser({ id: 2 });

type EntryId = string | number | null | undefined;

interface SetupOpts {
  entryId: EntryId;
  currentUser?: User | null;
}

/** Mounts the hook as a page would; each call is one visit to a page. */
const setup = ({ entryId, currentUser = USER }: SetupOpts) => {
  const { result, rerender, unmount } = renderHookWithProviders(
    (props: { entryId: EntryId }) => useSkeletonMemory(STORE, props.entryId),
    { initialProps: { entryId }, storeInitialState: { currentUser } },
  );

  return {
    remembered: () => result.current.remembered,
    remember: (layout: Layout) => result.current.remember(layout),
    goTo: (nextEntryId: EntryId) => rerender({ entryId: nextEntryId }),
    leave: unmount,
  };
};

describe("useSkeletonMemory", () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
    window.localStorage.clear();
  });

  it("remembers nothing on a first visit", () => {
    const { remembered } = setup({ entryId: "dashboard-1" });

    expect(remembered()).toBeUndefined();
  });

  it("returns on the next visit what was remembered on the last", () => {
    const firstVisit = setup({ entryId: "dashboard-1" });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: "dashboard-1" });

    expect(nextVisit.remembered()).toEqual({ rows: 4 });
  });

  it("keeps returning what was remembered when the caller mounted", () => {
    const firstVisit = setup({ entryId: "dashboard-1" });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: "dashboard-1" });
    nextVisit.remember({ rows: 9 });
    nextVisit.goTo("dashboard-1");

    expect(nextVisit.remembered()).toEqual({ rows: 4 });
  });

  it("keeps each entry apart", () => {
    const firstVisit = setup({ entryId: "dashboard-1" });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: "dashboard-2" });

    expect(nextVisit.remembered()).toBeUndefined();

    nextVisit.goTo("dashboard-1");

    expect(nextVisit.remembered()).toEqual({ rows: 4 });
  });

  it("takes a numeric entry id", () => {
    const firstVisit = setup({ entryId: 7 });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: 7 });

    expect(nextVisit.remembered()).toEqual({ rows: 4 });
  });

  it("doesn't return what another user remembered", () => {
    const firstVisit = setup({ entryId: "dashboard-1", currentUser: USER });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({
      entryId: "dashboard-1",
      currentUser: OTHER_USER,
    });

    expect(nextVisit.remembered()).toBeUndefined();
  });

  it("remembers nothing without a signed-in user", () => {
    const firstVisit = setup({ entryId: "dashboard-1", currentUser: null });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: "dashboard-1", currentUser: null });

    expect(nextVisit.remembered()).toBeUndefined();
    expect(window.localStorage).toHaveLength(0);
  });

  it.each([{ entryId: null }, { entryId: undefined }])(
    "remembers nothing without an entry id: $entryId",
    ({ entryId }) => {
      const firstVisit = setup({ entryId });
      firstVisit.remember({ rows: 4 });
      firstVisit.leave();

      const nextVisit = setup({ entryId });

      expect(nextVisit.remembered()).toBeUndefined();
      expect(window.localStorage).toHaveLength(0);
    },
  );

  it("remembers nothing inside the embedding SDK", () => {
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;

    const firstVisit = setup({ entryId: "dashboard-1" });
    firstVisit.remember({ rows: 4 });
    firstVisit.leave();

    const nextVisit = setup({ entryId: "dashboard-1" });

    expect(nextVisit.remembered()).toBeUndefined();
    expect(window.localStorage).toHaveLength(0);
  });

  it("doesn't read the host app's storage inside the embedding SDK", () => {
    writeSkeletonMemory(STORE, USER.id, "dashboard-1", { rows: 4 });
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;

    const { remembered } = setup({ entryId: "dashboard-1" });

    expect(remembered()).toBeUndefined();
  });
});
