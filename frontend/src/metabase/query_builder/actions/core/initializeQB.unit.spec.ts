import fetchMock from "fetch-mock";

import {
  createMockMetadata,
  createMockMetadataFromState,
} from "__support__/metadata";
import {
  createMockLocation,
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { cardApi, databaseApi, snippetApi } from "metabase/api";
import * as rtkEndpointUtils from "metabase/api/utils/run-rtk-endpoint";
import * as CardLib from "metabase/common/utils/card";
import * as questionActions from "metabase/questions/actions";
import { setErrorPage } from "metabase/redux/app";
import * as sharedQB from "metabase/redux/query-builder";
import type { PendingMetabotCard } from "metabase/redux/store";
import * as tableActions from "metabase/redux/tables";
import type { Location } from "metabase/router";
import * as Urls from "metabase/urls";
import { utf8_to_b64url } from "metabase/utils/encoding";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import type { JsMetadata } from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Card,
  DatabaseId,
  Segment,
  TableId,
  TestTemplateTag,
  UnsavedCard,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockSegment,
  createMockUnsavedCard,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import * as qbActions from "../../store/actions";
import * as querying from "../querying";

import * as cardActions from "./card";
import { initializeQB } from "./initializeQB";

type DisplayLock = { displayIsLocked?: boolean };
type TestCard = (Card & DisplayLock) | (UnsavedCard & DisplayLock);

type BaseSetupOpts = {
  user?: User | null;
  location: Location;
  params: Record<string, unknown>;
  hasDataPermissions?: boolean;
  pendingMetabotCard?: PendingMetabotCard | null;
  isSegmentLoaded?: boolean;
};

const SEGMENT = createMockSegment();

async function baseSetup({
  user,
  location,
  params,
  hasDataPermissions = true,
  pendingMetabotCard = null,
  isSegmentLoaded = true,
}: BaseSetupOpts) {
  jest.useFakeTimers();
  const createState = (segments: Segment[]) =>
    createMockState({
      qb: createMockQueryBuilderState({ pendingMetabotCard }),
      entities: createMockEntitiesState({
        databases: hasDataPermissions ? [createSampleDatabase()] : [],
        segments,
      }),
      currentUser:
        user === undefined
          ? createMockUser({
              permissions: createMockUserPermissions({
                can_create_queries: hasDataPermissions,
              }),
            })
          : user,
    });

  let state = createState(isSegmentLoaded ? [SEGMENT] : []);
  const getState = () => state;

  const fetchTableMetadataThunk = async () => undefined;
  jest
    .spyOn(tableActions, "fetchTableMetadata")
    .mockReturnValue(fetchTableMetadataThunk);

  // Pass actions through verbatim so callers that capture the result of
  // `dispatch(thunk)` (e.g. RTK Query's `endpoint.initiate(...)`) can still
  // call methods on it in tests where the snippet endpoint is mocked.
  const dispatch = jest.fn((action) => {
    if (action === fetchTableMetadataThunk) {
      state = createState([SEGMENT]);
    }
    return action;
  });
  await initializeQB(location, params)(dispatch, getState);
  jest.runOnlyPendingTimers();
  const metadata = createMockMetadataFromState(state);

  const actions = dispatch.mock.calls.find(
    (call) => call[0]?.type === sharedQB.INITIALIZE_QB,
  );
  const hasDispatchedInitAction = Array.isArray(actions);
  const result = hasDispatchedInitAction ? actions[0].payload : null;

  return { dispatch, state, result, metadata };
}

function getLocationForCard(
  card: TestCard,
  extra: Partial<Location> = {},
): Location {
  const isSaved = "id" in card;
  return createMockLocation({
    pathname: isSaved ? Urls.card(card) : Urls.serializedQuestion(card),
    hash: !isSaved ? CardLib.serializeCardForUrl(card) : "",
    ...extra,
  });
}

function getQueryParamsForCard(
  card: TestCard,
  extra: Record<string, unknown> = {},
): Record<string, unknown> {
  const isSaved = "id" in card;
  if (!isSaved) {
    return extra;
  }
  const nameSlug = card.name.toLowerCase().replaceAll(/ /g, "-");
  return {
    slug: `${card.id}-${nameSlug}`,
    ...extra,
  };
}

type SetupOpts = Omit<BaseSetupOpts, "location" | "params"> & {
  card: TestCard;
  location?: Location;
  params?: Record<string, unknown>;
};

async function setup({
  card,
  location = getLocationForCard(card),
  params = getQueryParamsForCard(card),
  ...opts
}: SetupOpts) {
  if ("id" in card) {
    fetchMock.get(`path:/api/card/${card.id}`, card);
  }

  jest
    .spyOn(cardActions, "loadCard")
    // Unjustified type cast. FIXME
    .mockReturnValue(Promise.resolve({ ...card } as Card));

  return baseSetup({ location, params, ...opts });
}

const SNIPPET: TestTemplateTag = {
  id: "id",
  "snippet-id": 1,
  "display-name": "foo",
  name: "foo",
  "snippet-name": "foo",
  type: "snippet",
};

const NATIVE_QUESTION_WITH_SNIPPET = Lib.createTestJsNativeQuery(
  SAMPLE_PROVIDER,
  {
    query: "select * from orders {{snippet: foo}}",
    templateTags: { "snippet: foo": SNIPPET },
  },
);

function createAdHocCard(opts?: Partial<UnsavedCard>): UnsavedCard {
  return createMockUnsavedCard({
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    ...opts,
  });
}

function createAdHocNativeCard(opts?: Partial<UnsavedCard>): UnsavedCard {
  return createMockUnsavedCard({
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

function createSavedStructuredCard(opts?: Partial<Card>): Card {
  return createMockCard({
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    ...opts,
  });
}

function createSavedNativeCard(opts?: Partial<Card>): Card {
  return createMockCard({
    query_type: "native",
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

function createStructuredModelCard(opts?: Partial<Card>): Card {
  return createSavedStructuredCard({ type: "model", ...opts });
}

function createNativeModelCard(opts?: Partial<Card>): Card {
  return createSavedNativeCard({ type: "model", ...opts });
}

// Silence `console.warn` / `console.error` at module load so that describe-body
// invocations of `setErrorPage(...)` (which logs via `console.error`) don't
// produce noise. `beforeAll` would fire too late — describes are registered
// during module evaluation.
const originalWarn = console.warn;
const originalError = console.error;
console.warn = jest.fn();
console.error = jest.fn();

describe("QB Actions > initializeQB", () => {
  afterAll(() => {
    console.warn = originalWarn;
    console.error = originalError;
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  const TEST_CASE = {
    SAVED_STRUCTURED_QUESTION: {
      card: createSavedStructuredCard(),
      questionType: "saved structured question",
    },
    UNSAVED_STRUCTURED_QUESTION: {
      card: createAdHocCard(),
      questionType: "ad-hoc structured question",
    },

    SAVED_NATIVE_QUESTION: {
      card: createSavedNativeCard(),
      questionType: "saved native question",
    },
    UNSAVED_NATIVE_QUESTION: {
      card: createAdHocNativeCard(),
      questionType: "unsaved native question",
    },

    STRUCTURED_MODEL: {
      card: createStructuredModelCard(),
      questionType: "structured model",
    },
    NATIVE_MODEL: {
      card: createNativeModelCard(),
      questionType: "native model",
    },
  };

  const ALL_TEST_CASES = Object.values(TEST_CASE);

  const SAVED_QUESTION_TEST_CASES = [
    TEST_CASE.SAVED_STRUCTURED_QUESTION,
    TEST_CASE.SAVED_NATIVE_QUESTION,
  ];

  const UNSAVED_QUESTION_TEST_CASES = [
    TEST_CASE.UNSAVED_STRUCTURED_QUESTION,
    TEST_CASE.UNSAVED_NATIVE_QUESTION,
  ];

  const MODEL_TEST_CASES = [TEST_CASE.STRUCTURED_MODEL, TEST_CASE.NATIVE_MODEL];

  const NATIVE_SNIPPETS_TEST_CASES = [
    {
      card: createSavedNativeCard({
        dataset_query: NATIVE_QUESTION_WITH_SNIPPET,
      }),
      questionType: "saved native question with snippets",
    },
    {
      card: createAdHocNativeCard({
        dataset_query: NATIVE_QUESTION_WITH_SNIPPET,
      }),
      questionType: "unsaved native question with snippets",
    },
  ];

  describe("common", () => {
    ALL_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("resets QB state before doing anything", async () => {
          const resetQBSpy = jest.spyOn(qbActions, "resetQB");
          await setup({ card });
          expect(resetQBSpy).toHaveBeenCalledTimes(1);
        });

        it("cancels running query before doing anything", async () => {
          const cancelQuerySpy = jest.spyOn(querying, "cancelQuery");
          await setup({ card });
          expect(cancelQuerySpy).toHaveBeenCalledTimes(1);
        });

        it("fetches question metadata", async () => {
          const loadMetadataForCardSpy = jest.spyOn(
            questionActions,
            "loadMetadataForCard",
          );

          await setup({ card });

          expect(loadMetadataForCardSpy).toHaveBeenCalledTimes(1);
          expect(loadMetadataForCardSpy).toHaveBeenCalledWith(
            expect.objectContaining(card),
          );
        });

        it("does not run non-runnable question queries", async () => {
          const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
          jest.spyOn(Question.prototype, "canRun").mockReturnValue(false);

          await setup({ card });

          expect(runQuestionQuerySpy).not.toHaveBeenCalled();
        });

        it("does not run question query in notebook mode", async () => {
          const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/notebook`,
          });

          await setup({ card, location });

          expect(runQuestionQuerySpy).not.toHaveBeenCalled();
        });

        it("passes object ID from params correctly", async () => {
          const params = getQueryParamsForCard(card, { objectId: 123 });
          const { result } = await setup({ card, params });
          expect(result.objectId).toBe(123);
        });

        it("passes object ID from the search string correctly", async () => {
          const location = getLocationForCard(card, {
            search: "?objectId=123",
          });
          const { result } = await setup({ card, location });
          expect(result.objectId).toBe("123");
        });

        it("sets original card id on the card", async () => {
          const { result } = await setup({ card });
          // Unjustified type cast. FIXME
          expect(result.card.original_card_id).toBe((card as Card).id);
        });

        it("sets QB mode correctly", async () => {
          const { result } = await setup({ card });
          expect(result.uiControls.queryBuilderMode).toBe("view");
        });

        it("sets QB mode to notebook if opening /notebook route", async () => {
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/notebook`,
          });

          const { result } = await setup({ card, location });

          expect(result.uiControls.queryBuilderMode).toBe("notebook");
        });
      });
    });
  });

  describe("saved questions and models", () => {
    [...SAVED_QUESTION_TEST_CASES, ...MODEL_TEST_CASES].forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("passes object ID from params correctly", async () => {
          const params = getQueryParamsForCard(card, { objectId: 123 });
          const { result } = await setup({ card: card, params });
          expect(result.objectId).toBe(123);
        });

        it("passes object ID from the search string correctly", async () => {
          const location = getLocationForCard(card, {
            search: "?objectId=123",
          });
          const { result } = await setup({ card: card, location });
          expect(result.objectId).toBe("123");
        });

        describe("newb modal", () => {
          it("shows modal if user has not yet seen it", async () => {
            const { result } = await setup({
              card: card,
              user: createMockUser({ is_qbnewb: true }),
            });
            expect(result.uiControls.isShowingNewbModal).toBe(true);
          });

          it("does not show modal if user has seen it", async () => {
            const { result } = await setup({
              card: card,
              user: createMockUser({ is_qbnewb: false }),
            });
            expect(result.uiControls.isShowingNewbModal).toBeFalsy();
          });
        });

        describe("archived card", () => {
          const baseParams = { card: { ...card, archived: true } };
          const archiveError = setErrorPage(
            expect.objectContaining({ data: { error_code: "archived" } }),
          );

          it("throws error for archived card if user is not logged in", async () => {
            const loggedOut = await setup({ ...baseParams, user: null });
            expect(loggedOut.dispatch).toHaveBeenCalledWith(archiveError);
          });

          it("does not throw error for archived card if user is logged in", async () => {
            const loggedIn = await setup({ ...baseParams });
            expect(loggedIn.dispatch).not.toHaveBeenCalledWith(archiveError);
          });
        });
      });
    });
  });

  describe("saved questions", () => {
    SAVED_QUESTION_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("locks question display", async () => {
          const { result } = await setup({ card });
          expect(result.card.displayIsLocked).toBe(true);
        });

        it("throws not found error when opening question with /model URL", async () => {
          const { dispatch } = await setup({
            card: card,
            location: createMockLocation({ pathname: `/model/${card}` }),
          });

          expect(dispatch).toHaveBeenCalledWith(
            setErrorPage(
              expect.objectContaining({ data: { error_code: "not-found" } }),
            ),
          );
        });

        it("runs question query in view mode", async () => {
          const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
          await setup({ card: card });
          expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
        });
      });
    });
  });

  describe("unsaved questions", () => {
    UNSAVED_QUESTION_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      const ORIGINAL_CARD_ID = 321;

      function getOriginalQuestionCard(opts?: Partial<Card>): Card {
        // Unjustified type cast. FIXME
        return {
          ...card,
          ...opts,
          id: ORIGINAL_CARD_ID,
        } as Card;
      }

      function setupWithOriginalQuestion({
        originalCard,
        card,
        ...opts
      }: SetupOpts & { originalCard: Card }) {
        const q = {
          ...card,
          original_card_id: ORIGINAL_CARD_ID,
        };

        fetchMock.get(`path:/api/card/${originalCard.id}`, originalCard);

        jest
          .spyOn(cardActions, "loadCard")
          // Unjustified type cast. FIXME
          .mockReturnValueOnce(Promise.resolve({ ...originalCard } as Card));

        return setup({ card: q, ...opts });
      }

      describe(questionType, () => {
        it("loads original card", async () => {
          const originalCard = getOriginalQuestionCard({ display: "line" });

          const { result } = await setupWithOriginalQuestion({
            card: card,
            originalCard,
          });

          expect(result.card.original_card_id).toBe(ORIGINAL_CARD_ID);
          expect(result.originalCard).toEqual(originalCard);
        });

        it("replaces card with original card if they're equal", async () => {
          const originalCard = getOriginalQuestionCard();

          const { result } = await setupWithOriginalQuestion({
            card: card,
            originalCard,
          });

          expect(result.card.original_card_id).toBeUndefined();
          expect(result.originalCard).toEqual(originalCard);
          expect(result.card).toEqual({
            ...originalCard,
            displayIsLocked: true,
          });
        });

        it("does not lock question display", async () => {
          const { result } = await setup({ card: card });
          expect(result.card.displayIsLocked).toBeFalsy();
        });

        it("does not show qbnewb modal", async () => {
          const { result } = await setup({
            card: card,
            user: createMockUser({ is_qbnewb: true }),
          });
          expect(result.uiControls.isShowingNewbModal).toBeFalsy();
        });

        it("handles error if couldn't deserialize card hash", async () => {
          const error = new Error("failed to deserialize card");
          jest.spyOn(CardLib, "deserializeCard").mockImplementation(() => {
            throw error;
          });

          const { dispatch } = await setup({ card: card });

          expect(dispatch).toHaveBeenCalledWith(setErrorPage(error));
        });
      });
    });
  });

  describe("unsaved structured questions", () => {
    const { card } = TEST_CASE.SAVED_STRUCTURED_QUESTION;

    it("runs question query in view mode", async () => {
      const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
      await setup({ card });
      expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
    });
  });

  describe("unsaved native questions", () => {
    const { card } = TEST_CASE.UNSAVED_NATIVE_QUESTION;

    it("doesn't run an ad-hoc native question in view mode automatically", async () => {
      const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
      await setup({ card });
      expect(runQuestionQuerySpy).not.toHaveBeenCalled();
    });

    describe("opened by Metabot", () => {
      const location = getLocationForCard(card);
      const url = `${location.pathname}${location.hash}`;
      const addedBaselines = (dispatch: jest.Mock) =>
        dispatch.mock.calls
          .map(([action]) => action)
          .filter(
            (action) => action?.type === sharedQB.ADD_METABOT_CARD_BASELINE,
          );

      it("records the question it loaded as Metabot's", async () => {
        const { dispatch, result } = await setup({
          card,
          location,
          pendingMetabotCard: { url },
        });

        expect(addedBaselines(dispatch)).toEqual([
          sharedQB.addMetabotCardBaseline({
            dataset_query: result.card.dataset_query,
            display: result.card.display,
            visualization_settings: result.card.visualization_settings,
            parameters: [],
          }),
        ]);
      });

      it("clears the pending card before anything else", async () => {
        const { dispatch } = await setup({
          card,
          location,
          pendingMetabotCard: { url },
        });

        const types = dispatch.mock.calls.map(([action]) => action?.type);
        expect(types[0]).toBe(sharedQB.SET_PENDING_METABOT_CARD);
        expect(dispatch).toHaveBeenCalledWith(
          sharedQB.setPendingMetabotCard(null),
        );
      });

      it("records nothing when Metabot was opening another question", async () => {
        const { dispatch } = await setup({
          card,
          location,
          pendingMetabotCard: { url: "/question#another-card" },
        });

        expect(addedBaselines(dispatch)).toEqual([]);
        expect(dispatch).toHaveBeenCalledWith(
          sharedQB.setPendingMetabotCard(null),
        );
      });

      it("records nothing when Metabot did not open it", async () => {
        const { dispatch } = await setup({ card, location });

        expect(addedBaselines(dispatch)).toEqual([]);
      });
    });
  });

  describe("questions with SQL that arrive in a link", () => {
    const NATIVE_JOIN_COLUMN = [
      "field",
      "M",
      { "base-type": "type/Text", "join-alias": "J" },
    ];

    const NATIVE_JOIN = {
      alias: "J",
      "source-query": { native: "select 'a' as M" },
      condition: ["=", NATIVE_JOIN_COLUMN, NATIVE_JOIN_COLUMN],
      fields: [NATIVE_JOIN_COLUMN],
    };

    function createLinkLocation(card: Record<string, unknown>) {
      return createMockLocation({
        pathname: "/question",
        hash: `#${utf8_to_b64url(JSON.stringify(card))}`,
      });
    }

    function createLegacyCard(query: Record<string, unknown>) {
      return {
        dataset_query: {
          database: SAMPLE_DB_ID,
          type: "query",
          query: { "source-table": ORDERS_ID, limit: 1, ...query },
        },
        display: "table",
        visualization_settings: {},
      };
    }

    async function setupLink(card: Record<string, unknown>) {
      const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
      const { result } = await baseSetup({
        location: createLinkLocation(card),
        params: {},
      });
      return { result, runQuestionQuerySpy };
    }

    it("doesn't run a native question that claims to be saved", async () => {
      const { result, runQuestionQuerySpy } = await setupLink({
        ...createAdHocNativeCard(),
        id: 1,
      });

      expect(result.card).not.toHaveProperty("id");
      expect(result.uiControls.isNativeEditorOpen).toBe(true);
      expect(runQuestionQuerySpy).not.toHaveBeenCalled();
    });

    it("doesn't run a question with SQL inside a join", async () => {
      const { result, runQuestionQuerySpy } = await setupLink(
        createLegacyCard({ joins: [NATIVE_JOIN] }),
      );

      expect(result.card).toBeDefined();
      expect(runQuestionQuerySpy).not.toHaveBeenCalled();
    });

    it("doesn't run a question with SQL inside a join that claims to be saved", async () => {
      const { result, runQuestionQuerySpy } = await setupLink({
        ...createLegacyCard({ joins: [NATIVE_JOIN] }),
        id: 1,
      });

      expect(result.card).toBeDefined();
      expect(runQuestionQuerySpy).not.toHaveBeenCalled();
    });

    it("doesn't run a question with SQL inside a nested join", async () => {
      const { result, runQuestionQuerySpy } = await setupLink(
        createLegacyCard({
          joins: [
            {
              ...NATIVE_JOIN,
              "source-query": {
                "source-table": ORDERS_ID,
                joins: [NATIVE_JOIN],
              },
            },
          ],
        }),
      );

      expect(result.card).toBeDefined();
      expect(runQuestionQuerySpy).not.toHaveBeenCalled();
    });

    it("runs a question without SQL", async () => {
      const { runQuestionQuerySpy } = await setupLink(createLegacyCard({}));
      expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
    });
  });

  describe("unsaved structured questions opened by Metabot", () => {
    const { card } = TEST_CASE.UNSAVED_STRUCTURED_QUESTION;

    it("records nothing", async () => {
      const location = getLocationForCard(card);
      const { dispatch } = await setup({
        card,
        location,
        pendingMetabotCard: { url: `${location.pathname}${location.hash}` },
      });

      expect(
        dispatch.mock.calls.filter(
          ([action]) => action?.type === sharedQB.ADD_METABOT_CARD_BASELINE,
        ),
      ).toEqual([]);
    });
  });

  describe("models", () => {
    MODEL_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("doesn't lock display", async () => {
          const { result } = await setup({ card });
          expect(result.card.displayIsLocked).toBeFalsy();
        });

        it("runs question query on /query route", async () => {
          const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/query`,
          });

          await setup({ card, location });

          expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
        });

        it("runs question query on /metadata route", async () => {
          const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/metadata`,
          });

          await setup({ card, location });

          expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
        });

        it("sets UI state correctly for /query route", async () => {
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/query`,
          });

          const { result } = await setup({ card, location });

          expect(result.uiControls.queryBuilderMode).toBe("dataset");
          expect(result.uiControls.datasetEditorTab).toBe("query");
        });

        it("sets UI state correctly for /columns route", async () => {
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/columns`,
          });

          const { result } = await setup({ card, location });

          expect(result.uiControls.queryBuilderMode).toBe("dataset");
          expect(result.uiControls.datasetEditorTab).toBe("columns");
        });

        it("sets UI state correctly for /metadata route", async () => {
          const baseUrl = Urls.card(card);
          const location = getLocationForCard(card, {
            pathname: `${baseUrl}/metadata`,
          });

          const { result } = await setup({ card, location });

          expect(result.uiControls.queryBuilderMode).toBe("dataset");
          expect(result.uiControls.datasetEditorTab).toBe("metadata");
        });
      });
    });
  });

  describe("native questions with snippets", () => {
    NATIVE_SNIPPETS_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      type SnippetsSetupOpts = Omit<SetupOpts, "card"> & {
        hasDatabaseWritePermission?: boolean;
        snippet?: { id: number; name: string };
      };

      function setupSnippets({
        hasDatabaseWritePermission = true,
        snippet,
        ...opts
      }: SnippetsSetupOpts) {
        const clone = { ...card };

        const initiateSpy = jest
          .spyOn(snippetApi.endpoints.listSnippets, "initiate")
          // Unjustified type cast. FIXME
          .mockReturnValue({
            unwrap: () => Promise.resolve(snippet ? [snippet] : []),
            unsubscribe: jest.fn(),
            // RTK Query's internal action creator return shape — we only need
            // `unwrap`/`unsubscribe` for the production code path.
          } as any);

        return setup({
          card: clone,
          hasDataPermissions: hasDatabaseWritePermission,
          ...opts,
        }).then((res) => ({ ...res, initiateSpy }));
      }

      describe(questionType, () => {
        it("loads snippets if have DB write permissions", async () => {
          const { initiateSpy } = await setupSnippets({
            hasDatabaseWritePermission: true,
          });
          expect(initiateSpy).toHaveBeenCalledTimes(1);
        });

        it("does not load snippets if missing DB write permissions", async () => {
          const { initiateSpy } = await setupSnippets({
            hasDatabaseWritePermission: false,
          });

          expect(initiateSpy).not.toHaveBeenCalled();
        });

        it("replaces snippet names with fresh ones from the backend", async () => {
          const { result, metadata } = await setupSnippets({
            snippet: {
              // Unjustified type cast. FIXME
              id: SNIPPET["snippet-id"] as number,
              name: "bar",
            },
          });
          const formattedQuestion = new Question(result.card, metadata);

          expect(
            Lib.rawNativeQuery(formattedQuestion.query()).toLowerCase(),
          ).toBe("select * from orders {{snippet: bar}}");
        });
      });
    });
  });

  describe("native questions with card references", () => {
    const REFERENCED_CARD = createMockCard({ id: 10, name: "Bob's Café" });

    function setupCardReference({ tagName }: { tagName: string }) {
      const actualRunRtkEndpoint = rtkEndpointUtils.runRtkEndpoint;
      jest
        .spyOn(rtkEndpointUtils, "runRtkEndpoint")
        .mockImplementation((request, dispatch, endpoint, options) =>
          endpoint === cardApi.endpoints.getCard
            ? Promise.resolve(REFERENCED_CARD)
            : actualRunRtkEndpoint(request, dispatch, endpoint, options),
        );

      return setup({
        card: createSavedNativeCard({
          dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
            query: `SELECT * FROM {{${tagName}}}`,
            templateTags: {
              [tagName]: {
                name: tagName,
                "display-name": tagName,
                type: "card",
                "card-id": REFERENCED_CARD.id,
              },
            },
          }),
        }),
      });
    }

    function getQueryText(card: Card, metadata: JsMetadata) {
      return Lib.rawNativeQuery(new Question(card, metadata).query());
    }

    function isDirty(
      { card, originalCard }: { card: Card; originalCard: Card },
      metadata: JsMetadata,
    ) {
      return new Question(card, metadata).isDirtyComparedTo(
        new Question(originalCard, metadata),
      );
    }

    it("fetches the card that the tag references", async () => {
      await setupCardReference({ tagName: "#10-bobs-cafe" });

      expect(rtkEndpointUtils.runRtkEndpoint).toHaveBeenCalledWith(
        { id: REFERENCED_CARD.id, ignore_error: true },
        expect.anything(),
        cardApi.endpoints.getCard,
      );
    });

    it("keeps a card reference unchanged when its tag name matches the name the frontend generates", async () => {
      const { result, metadata } = await setupCardReference({
        tagName: "#10-bobs-cafe",
      });

      expect(getQueryText(result.card, metadata)).toBe(
        "SELECT * FROM {{#10-bobs-cafe}}",
      );
      expect(isDirty(result, metadata)).toBe(false);
    });

    it("renames a card reference whose tag name does not match the name the frontend generates", async () => {
      const { result, metadata } = await setupCardReference({
        tagName: "#10-foo",
      });

      expect(getQueryText(result.card, metadata)).toBe(
        "SELECT * FROM {{#10-bobs-cafe}}",
      );
      expect(isDirty(result, metadata)).toBe(true);
    });
  });

  function startInitializeDB(
    card: Card,
    dispatch: jest.Mock,
    getState: () => ReturnType<typeof createMockState>,
  ) {
    return initializeQB(getLocationForCard(card), getQueryParamsForCard(card))(
      dispatch,
      getState,
    );
  }

  function makeState() {
    const state = createMockState({
      entities: createMockEntitiesState({
        databases: [createSampleDatabase()],
      }),
      currentUser: createMockUser({
        permissions: createMockUserPermissions({ can_create_queries: true }),
      }),
    });
    return { state, getState: () => state };
  }

  describe("staleness / overlapping initializeQB calls", () => {
    it("aborts a stale initializeQB once a newer one is in flight", async () => {
      const firstCard = createSavedStructuredCard({ id: 1, name: "first" });
      const secondCard = createSavedStructuredCard({ id: 2, name: "second" });

      const { getState } = makeState();
      const dispatch = jest.fn((action) => action);

      let resolveFirstLoad!: (card: Card) => void;
      const firstLoadPromise = new Promise<Card>((resolve) => {
        resolveFirstLoad = resolve;
      });

      jest
        .spyOn(cardActions, "loadCard")
        .mockReturnValueOnce(firstLoadPromise)
        // Unjustified type cast. FIXME
        .mockReturnValueOnce(Promise.resolve(secondCard as Card));

      fetchMock.get(`path:/api/card/${firstCard.id}`, firstCard);
      fetchMock.get(`path:/api/card/${secondCard.id}`, secondCard);

      // First init: hangs on loadCard
      const firstInit = startInitializeDB(firstCard, dispatch, getState);
      await Promise.resolve();

      // Second init runs to completion, superseding the first
      await startInitializeDB(secondCard, dispatch, getState);
      jest.runOnlyPendingTimers();

      // Unblock the first init; it should bail out once it sees the version
      // has been superseded.
      resolveFirstLoad(firstCard);
      await firstInit;
      jest.runOnlyPendingTimers();

      const initActions = dispatch.mock.calls.filter(
        (call) => call[0]?.type === sharedQB.INITIALIZE_QB,
      );
      expect(initActions).toHaveLength(1);
      expect(initActions[0][0].payload.card.id).toBe(secondCard.id);
    });

    it("does not dispatch setErrorPage from a stale init even when its card would have errored", async () => {
      const firstCard = createSavedStructuredCard({
        id: 1,
        name: "archived first",
        archived: true,
      });
      const secondCard = createSavedStructuredCard({ id: 2, name: "second" });

      // user=null + archived first card → archived setErrorPage on the stale path
      const state = createMockState({
        entities: createMockEntitiesState({
          databases: [createSampleDatabase()],
        }),
        currentUser: null,
      });
      const getState = () => state;
      const dispatch = jest.fn((action) => action);

      let resolveFirstLoad!: (card: Card) => void;
      const firstLoadPromise = new Promise<Card>((resolve) => {
        resolveFirstLoad = resolve;
      });

      jest
        .spyOn(cardActions, "loadCard")
        .mockReturnValueOnce(firstLoadPromise)
        // Unjustified type cast. FIXME
        .mockReturnValueOnce(Promise.resolve(secondCard as Card));

      fetchMock.get(`path:/api/card/${firstCard.id}`, firstCard);
      fetchMock.get(`path:/api/card/${secondCard.id}`, secondCard);

      const firstInit = startInitializeDB(firstCard, dispatch, getState);
      await Promise.resolve();

      await startInitializeDB(secondCard, dispatch, getState);
      jest.runOnlyPendingTimers();

      resolveFirstLoad(firstCard);
      await firstInit;
      jest.runOnlyPendingTimers();

      const archiveError = setErrorPage(
        expect.objectContaining({ data: { error_code: "archived" } }),
      );
      expect(dispatch).not.toHaveBeenCalledWith(archiveError);
    });
  });

  describe("database list preload", () => {
    it("loads the database list before dispatching INITIALIZE_QB so the data selector mounts with a complete list (metabase#75173)", async () => {
      const card = createSavedStructuredCard({ id: 1, name: "first" });
      const { getState } = makeState();
      const dispatch = jest.fn((action) => action);

      jest.spyOn(cardActions, "loadCard").mockResolvedValue(card);

      const databasesRequest = defer();
      const runRtkEndpointSpy = jest
        .spyOn(rtkEndpointUtils, "runRtkEndpoint")
        .mockReturnValue(databasesRequest.promise);

      const initializeDBPromise = startInitializeDB(card, dispatch, getState);

      expect(runRtkEndpointSpy).toHaveBeenCalledWith(
        { "can-query": true },
        dispatch,
        databaseApi.endpoints.listDatabases,
        { forceRefetch: false },
      );
      expect(dispatch).not.toHaveBeenCalledWith(
        expect.objectContaining({ type: sharedQB.INITIALIZE_QB }),
      );

      databasesRequest.resolve();
      await initializeDBPromise;

      expect(dispatch).toHaveBeenCalledWith(
        expect.objectContaining({ type: sharedQB.INITIALIZE_QB }),
      );
    });
  });

  describe("blank question", () => {
    type BlankSetupOpts = Omit<BaseSetupOpts, "location" | "params"> & {
      db?: DatabaseId;
      table?: TableId;
      segment?: number;
    };

    function setupBlank({ db, table, segment, ...opts }: BlankSetupOpts = {}) {
      const hashParams = [
        db ? `db=${db}` : "",
        table ? `table=${table}` : "",
        segment ? `segment=${segment}` : "",
      ].filter(Boolean);

      let hash = hashParams.join("&");
      if (hash) {
        hash = "#?" + hash;
      }

      const location = createMockLocation({
        pathname: "/question",
        hash,
      });

      const params = {
        db: db ? String(db) : undefined,
        table: table ? String(table) : undefined,
        segment: segment ? String(segment) : undefined,
      };

      return baseSetup({ location, params, ...opts });
    }

    async function setupOrdersTable(
      opts: Omit<BlankSetupOpts, "db" | "table"> = {},
    ) {
      const { result, metadata, ...rest } = await setupBlank({
        db: SAMPLE_DB_ID,
        table: ORDERS_ID,
        ...opts,
      });

      const question = new Question(result.card, metadata);
      const query = question.query();

      return {
        question,
        query,
        result,
        metadata,
        ...rest,
      };
    }

    it("constructs a card based on provided 'db' param", async () => {
      const expectedCard = Question.create({
        metadata: createMockMetadata(),
        DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
      }).card();

      const { result, metadata } = await setupBlank({ db: SAMPLE_DB_ID });
      const question = new Question(result.card, metadata);
      const query = question.query();

      expect(
        Lib.areQueriesEqual(
          result.card.dataset_query,
          expectedCard.dataset_query,
        ),
      ).toBe(true);
      expect(Lib.primarySourceTableId(query)).toBe(null);
      expect(result.originalCard).toBeUndefined();
    });

    it("constructs a card based on provided 'db' and 'table' params", async () => {
      const { result, metadata } = await setupOrdersTable();
      const expectedCard = Question.create({
        DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
        DEPRECATED_RAW_MBQL_tableId: ORDERS_ID,
        metadata,
      })
        .setDefaultDisplay()
        .card();

      expect(
        Lib.areQueriesEqual(
          result.card.dataset_query,
          expectedCard.dataset_query,
        ),
      ).toBe(true);
      expect(result.originalCard).toBeUndefined();
    });

    it("applies 'segment' param correctly", async () => {
      const { query } = await setupOrdersTable({ segment: SEGMENT.id });
      const stageIndex = -1;
      const [filter] = Lib.filters(query, stageIndex);
      const filterInfo = Lib.displayInfo(query, stageIndex, filter);

      expect(filterInfo.displayName).toEqual(SEGMENT.name);
    });

    it("applies 'segment' param when segment is not loaded yet", async () => {
      const { query } = await setupOrdersTable({
        segment: SEGMENT.id,
        isSegmentLoaded: false,
      });
      const stageIndex = -1;
      const [filter] = Lib.filters(query, stageIndex);
      const filterInfo = Lib.displayInfo(query, stageIndex, filter);

      expect(filterInfo.displayName).toEqual(SEGMENT.name);
    });

    it("fetches question metadata", async () => {
      const loadMetadataForCardSpy = jest.spyOn(
        questionActions,
        "loadMetadataForCard",
      );

      const { question } = await setupOrdersTable();

      expect(loadMetadataForCardSpy).toHaveBeenCalledTimes(1);
      expect(loadMetadataForCardSpy).toHaveBeenCalledWith(
        expect.objectContaining(question.card()),
      );
    });

    it("runs question query", async () => {
      const runQuestionQuerySpy = jest.spyOn(querying, "runQuestionQuery");
      await setupOrdersTable();
      expect(runQuestionQuerySpy).toHaveBeenCalledTimes(1);
    });

    it("does not lock question display", async () => {
      const { result } = await setupOrdersTable();
      expect(result.card.displayIsLocked).toBeFalsy();
    });

    it("does not show qbnewb modal", async () => {
      const { result } = await setupOrdersTable({
        user: createMockUser({ is_qbnewb: true }),
      });
      expect(result.uiControls.isShowingNewbModal).toBeFalsy();
    });
  });

  describe("table route (/table/:slug)", () => {
    function setupTableRoute(
      tableId: TableId,
      opts: Omit<BaseSetupOpts, "location" | "params"> = {},
    ) {
      const slug = `${tableId}-orders`;
      const location = createMockLocation({ pathname: `/table/${slug}` });
      return baseSetup({ location, params: { slug }, ...opts });
    }

    it("builds the table's default ad-hoc question from the slug", async () => {
      const { result, metadata } = await setupTableRoute(ORDERS_ID);
      const expectedCard = Question.create({
        DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
        DEPRECATED_RAW_MBQL_tableId: ORDERS_ID,
        metadata,
      })
        .setDefaultDisplay()
        .card();

      expect(
        Lib.areQueriesEqual(
          result.card.dataset_query,
          expectedCard.dataset_query,
        ),
      ).toBe(true);
      expect(result.originalCard).toBeUndefined();
    });

    it("treats the slug as a table, not a saved card (does not load a card)", async () => {
      const loadCardSpy = jest.spyOn(cardActions, "loadCard");
      await setupTableRoute(ORDERS_ID);
      expect(loadCardSpy).not.toHaveBeenCalled();
    });

    it("renders an unsaved (ad-hoc) question", async () => {
      const { result } = await setupTableRoute(ORDERS_ID);
      expect(result.card.id).toBeUndefined();
      expect(result.card.displayIsLocked).toBeFalsy();
    });

    it("shows a not-found error for an unknown table", async () => {
      const { dispatch } = await setupTableRoute(999999);
      expect(dispatch).toHaveBeenCalledWith(
        setErrorPage(
          expect.objectContaining({ data: { error_code: "not-found" } }),
        ),
      );
    });
  });
});
