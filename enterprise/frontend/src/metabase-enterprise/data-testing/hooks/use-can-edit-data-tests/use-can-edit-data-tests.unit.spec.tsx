import fetchMock from "fetch-mock";

import {
  setupActionEndpoints,
  setupCardEndpoints,
  setupDatabaseListEndpointError,
  setupDatabasesEndpoints,
  setupGetTransformEndpoint,
  setupMeasureEndpoint,
  setupSegmentEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import { transformApi } from "metabase/api";
import type { DataTestType, Database } from "metabase-types/api";
import {
  createMockCard,
  createMockDatabase,
  createMockMeasure,
  createMockPythonTransformSource,
  createMockQueryAction,
  createMockSegment,
  createMockTable,
  createMockTransform,
} from "metabase-types/api/mocks";

import type { DataTestSubjectId } from "../../types";

import { useCanEditDataTests } from "./use-can-edit-data-tests";

const DATABASE_ID = 1;
const TABLE_ID = 10;
const SUBJECT_ID = 20;
const OTHER_SUBJECT_ID = 21;

type SubjectOpts = {
  subjectId: DataTestSubjectId;
  canWrite?: boolean;
};

type SetupOpts = {
  testType: DataTestType;
  subjects?: SubjectOpts[];
  databaseOverrides?: Partial<Database>;
  isWorktreeReadOnly?: boolean;
  setupDatabaseList?: (database: Database) => void;
};

function createDatabase(overrides: Partial<Database> = {}) {
  return createMockDatabase({
    id: DATABASE_ID,
    native_permissions: "write",
    transforms_permissions: "write",
    settings: { "database-enable-actions": true },
    ...overrides,
  });
}

function setupSubject(
  testType: DataTestType,
  { subjectId, canWrite = true }: SubjectOpts,
) {
  switch (testType) {
    case "card":
      setupCardEndpoints(
        createMockCard({
          id: subjectId,
          type: "metric",
          database_id: DATABASE_ID,
          can_write: canWrite,
        }),
      );
      return;
    case "action":
      setupActionEndpoints(
        createMockQueryAction({
          id: subjectId,
          database_id: DATABASE_ID,
          can_write: canWrite,
        }),
      );
      return;
    case "segment":
      setupSegmentEndpoint(
        createMockSegment({ id: subjectId, table_id: TABLE_ID }),
      );
      setupTableEndpoints(
        createMockTable({ id: TABLE_ID, db_id: DATABASE_ID }),
      );
      return;
    case "measure":
      setupMeasureEndpoint(
        createMockMeasure({ id: subjectId, table_id: TABLE_ID }),
      );
      setupTableEndpoints(
        createMockTable({ id: TABLE_ID, db_id: DATABASE_ID }),
      );
      return;
    case "transform":
      setupGetTransformEndpoint(
        createMockTransform({
          id: subjectId,
          source: createMockPythonTransformSource({
            sourceDatabase: DATABASE_ID,
          }),
        }),
      );
      return;
  }
}

function setup({
  testType,
  subjects = [{ subjectId: SUBJECT_ID }],
  databaseOverrides,
  isWorktreeReadOnly = false,
  setupDatabaseList = (database) => setupDatabasesEndpoints([database]),
}: SetupOpts) {
  setupDatabaseList(createDatabase(databaseOverrides));
  subjects.forEach((subject) => setupSubject(testType, subject));

  return renderHookWithProviders(
    () =>
      subjects.map(({ subjectId }) => useCanEditDataTests(testType, subjectId)),
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "git-sync-enabled": isWorktreeReadOnly,
          "git-sync-type": isWorktreeReadOnly ? "read-only" : "read-write",
        }),
      }),
    },
  );
}

async function setupLoaded(opts: SetupOpts) {
  const { result } = setup(opts);
  await waitFor(() =>
    expect(result.current.every(({ isLoading }) => !isLoading)).toBe(true),
  );
  result.current.forEach(({ error }) => expect(error).toBeUndefined());
  return result.current;
}

function setupDeferredDatabaseList(database: Database) {
  let respond: () => void = () => undefined;
  const response = new Promise<void>((resolve) => {
    respond = resolve;
  }).then(() => ({ data: [database], total: 1 }));
  fetchMock.get("path:/api/database", response, { name: "database-list" });
  return () => act(async () => respond());
}

describe("useCanEditDataTests", () => {
  describe.each<DataTestType>(["card", "segment", "measure"])(
    "%s tests",
    (testType) => {
      it(`lets a user with native write permission edit ${testType} tests`, async () => {
        const [{ canEdit }] = await setupLoaded({ testType });
        expect(canEdit).toBe(true);
      });

      it(`doesn't let a user without native write permission edit ${testType} tests`, async () => {
        const [{ canEdit }] = await setupLoaded({
          testType,
          databaseOverrides: { native_permissions: "none" },
        });
        expect(canEdit).toBe(false);
      });

      it(`doesn't let anyone edit ${testType} tests in a read-only worktree`, async () => {
        const [{ canEdit }] = await setupLoaded({
          testType,
          isWorktreeReadOnly: true,
        });
        expect(canEdit).toBe(false);
      });
    },
  );

  it("doesn't let a user edit tests of a metric they can't write", async () => {
    const [writable, readOnly] = await setupLoaded({
      testType: "card",
      subjects: [
        { subjectId: SUBJECT_ID, canWrite: true },
        { subjectId: OTHER_SUBJECT_ID, canWrite: false },
      ],
    });
    expect(writable.canEdit).toBe(true);
    expect(readOnly.canEdit).toBe(false);
  });

  it("doesn't let a user edit tests of an action they can't write", async () => {
    const [writable, readOnly] = await setupLoaded({
      testType: "action",
      subjects: [
        { subjectId: SUBJECT_ID, canWrite: true },
        { subjectId: OTHER_SUBJECT_ID, canWrite: false },
      ],
    });
    expect(writable.canEdit).toBe(true);
    expect(readOnly.canEdit).toBe(false);
  });

  describe("transform tests", () => {
    it("lets a user with transform write permission edit transform tests", async () => {
      const [{ canEdit }] = await setupLoaded({ testType: "transform" });
      expect(canEdit).toBe(true);
    });

    it("doesn't let a user without transform write permission edit transform tests", async () => {
      const [{ canEdit }] = await setupLoaded({
        testType: "transform",
        databaseOverrides: { transforms_permissions: "none" },
      });
      expect(canEdit).toBe(false);
    });

    it("doesn't let a user edit transform tests before their permission is known", async () => {
      let respond: () => Promise<void> = async () => undefined;
      const { result, store } = setup({
        testType: "transform",
        databaseOverrides: { transforms_permissions: "none" },
        setupDatabaseList: (database) => {
          respond = setupDeferredDatabaseList(database);
        },
      });

      await waitFor(() =>
        expect(
          transformApi.endpoints.getTransform.select(SUBJECT_ID)(
            store.getState(),
          ).isSuccess,
        ).toBe(true),
      );
      expect(fetchMock.callHistory.called("path:/api/database")).toBe(true);
      const [pending] = result.current;
      await respond();
      await waitFor(() => expect(result.current[0].isLoading).toBe(false));
      const [loaded] = result.current;

      expect(pending.isLoading).toBe(true);
      expect(pending.canEdit).toBe(false);
      expect(loaded.canEdit).toBe(false);
    });

    it("doesn't let a user edit transform tests when their permission can't be loaded", async () => {
      const { result } = setup({
        testType: "transform",
        setupDatabaseList: () =>
          setupDatabaseListEndpointError({
            status: 500,
            body: { message: "Database list failed" },
          }),
      });

      await waitFor(() => expect(result.current[0].error).toBeDefined());
      const [failed] = result.current;
      expect(failed.isLoading).toBe(false);
      expect(failed.canEdit).toBe(false);
    });
  });
});
