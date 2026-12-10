// updateUrl compares the path it is about to write with the current URL and with
// the router's pending navigation. Under a subpath deployment both of those carry
// the basename, while the path updateUrl writes does not (the router adds it).
// These run the same scenarios with and without a basename, against a real
// router, to show the comparisons agree in both.

import { createMockMetadataFromState } from "__support__/metadata";
import {
  createMockQueryBuilderState,
  createMockQueryBuilderUIControlsState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  type NavigateOptions,
  type To,
  createMemoryAppRouter,
  getPendingNavigationPath,
  navigate,
} from "metabase/router";
import { setBasename } from "metabase/utils/basename";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { updateUrl } from "./url";

registerVisualizations();

jest.mock("metabase/router", () => ({
  ...jest.requireActual("metabase/router"),
  navigate: jest.fn(),
}));

const CARD_PATH = "/question/1-question";

function buildSavedQuestion(): Question {
  const card = createMockCard({
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  });
  const entities = createMockEntitiesState({
    databases: [createSampleDatabase()],
    questions: [card],
  });
  const metadata = createMockMetadataFromState(createMockState({ entities }));
  return new Question(card, metadata);
}

// A router whose question route is a `route.lazy` chunk that never loads, so a
// navigation to it stays pending, as it does while the chunk downloads.
function createRouterWithPendingQuestionRoute(basename: string) {
  const router = createMemoryAppRouter(
    [
      { path: "/", element: null },
      { path: "/question/:slug", lazy: () => new Promise(() => {}) },
    ],
    `${basename}/`,
    basename || undefined,
  );
  return router;
}

function getLastNavigation() {
  // jest types the calls of overloaded `navigate` by its `(delta)` overload;
  // updateUrl only calls the `(to, options)` one.
  const calls = jest.mocked(navigate).mock.calls as unknown as Array<
    [To, NavigateOptions | undefined]
  >;
  return calls.at(-1) ?? null;
}

async function runUpdateUrl(
  question: Question,
  currentState: { card: Card; serializedCard: string } | null,
) {
  const qb = createMockQueryBuilderState({
    card: question.card(),
    originalCard: question.card(),
    currentState,
    uiControls: createMockQueryBuilderUIControlsState({
      queryBuilderMode: "view",
    }),
  });
  const getState = () => ({ ...createMockState(), qb });
  await updateUrl(question, { dirty: false })(jest.fn(), getState);
}

describe.each(["", "/metabase"])("updateUrl with basename %j", (basename) => {
  beforeEach(() => {
    setBasename(basename);
    jest.mocked(navigate).mockClear();
    jest.spyOn(console, "warn").mockImplementation(() => {});
  });

  afterEach(() => {
    setBasename("");
    jest.restoreAllMocks();
  });

  // metabase#51020: after a save, the card's own page can still be loading when
  // the URL sync runs. A pending navigation to the path the sync writes is the
  // card's own, so the sync must still write it.
  it("syncs the URL when the pending navigation targets the card's own path", async () => {
    window.history.replaceState({}, "", `${basename}/question`);
    const router = createRouterWithPendingQuestionRoute(basename);
    // Never settles: the lazy chunk never loads.
    void router.navigate(CARD_PATH);
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(router.state.navigation.state).toBe("loading");
    expect(getPendingNavigationPath()).toBe(CARD_PATH);

    await runUpdateUrl(buildSavedQuestion(), null);

    const navigation = getLastNavigation();
    expect(navigation).not.toBeNull();
    expect(navigation?.[0]).toMatchObject({ pathname: CARD_PATH });
  });

  it("does not navigate when the URL already shows the unchanged card", async () => {
    window.history.replaceState({}, "", `${basename}${CARD_PATH}`);
    const question = buildSavedQuestion();

    await runUpdateUrl(question, {
      card: question.card(),
      serializedCard: "",
    });

    expect(navigate).not.toHaveBeenCalled();
  });
});
