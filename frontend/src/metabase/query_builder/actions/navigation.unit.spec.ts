import { isAction } from "@reduxjs/toolkit";

// Pins the QB location-change read seam, the counterpart to url.ts which
// produces the pushes. locationChanged decides between re-running initializeQB
// and dispatching popState based on the navigation type plus location.state. The
// router migration re-plumbs this read seam, so this locks the current matrix.
import { getMainStore } from "__support__/entities-store";
import { createMockQueryBuilderState } from "__support__/state";
import { metabotApi } from "metabase/metabot/api";
import type { Location } from "metabase/router";
import { createMockCard } from "metabase-types/api/mocks";

import * as initializeQBModule from "./core/initializeQB";
import { POP_STATE, locationChanged, popState } from "./navigation";

const loc = (over: Partial<Location<unknown>> = {}): Location<unknown> => ({
  pathname: "/question/1",
  search: "",
  hash: "",
  key: "default",
  state: null,
  ...over,
});

describe("locationChanged", () => {
  const dispatch = jest.fn((action: unknown) => action);
  const initialize = jest.fn(async () => {});
  let initSpy: jest.SpiedFunction<typeof initializeQBModule.initializeQB>;

  beforeEach(() => {
    dispatch.mockClear();
    initSpy = jest
      .spyOn(initializeQBModule, "initializeQB")
      .mockReturnValue(initialize);
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("does nothing when location and nextLocation are the same reference", () => {
    const location = loc();

    locationChanged(location, location, {}, "PUSH")(dispatch);

    expect(dispatch).not.toHaveBeenCalled();
    expect(initSpy).not.toHaveBeenCalled();
  });

  it("re-initializes QB on an external PUSH to a different pathname", () => {
    const location = loc({ pathname: "/question/1" });
    const nextLocation = loc({
      pathname: "/question/2",
      state: null,
    });
    const nextParams = { slug: "2" };

    locationChanged(location, nextLocation, nextParams, "PUSH")(dispatch);

    expect(initSpy).toHaveBeenCalledTimes(1);
    expect(initSpy).toHaveBeenCalledWith(nextLocation, nextParams);
    expect(dispatch.mock.calls).toEqual([[initialize]]);
  });

  it("ignores an app-initiated PUSH that carries state", () => {
    const location = loc({ pathname: "/question/1" });
    const nextLocation = loc({
      pathname: "/question/2",
      state: { card: { id: 2 } },
    });

    locationChanged(location, nextLocation, {}, "PUSH")(dispatch);

    expect(initSpy).not.toHaveBeenCalled();
    expect(dispatch).not.toHaveBeenCalled();
  });

  it("re-initializes QB on an external REPLACE", () => {
    const location = loc({ pathname: "/question/1" });
    const nextLocation = loc({
      pathname: "/question/2",
      state: null,
    });

    locationChanged(location, nextLocation, {}, "REPLACE")(dispatch);

    expect(initSpy).toHaveBeenCalledTimes(1);
    expect(dispatch.mock.calls).toEqual([[initialize]]);
  });

  it("ignores an app-initiated REPLACE that carries state", () => {
    const location = loc({ pathname: "/question/1" });
    const nextLocation = loc({
      pathname: "/question/2",
      state: { card: { id: 2 } },
    });

    locationChanged(location, nextLocation, {}, "REPLACE")(dispatch);

    expect(initSpy).not.toHaveBeenCalled();
    expect(dispatch).not.toHaveBeenCalled();
  });

  it.each([
    {
      name: "external POP to a different URL",
      pathname: "/question/2",
      state: null,
      popCount: 1,
      initCount: 1,
    },
    {
      name: "app POP to a different URL",
      pathname: "/question/2",
      state: {},
      popCount: 1,
      initCount: 0,
    },
    {
      name: "POP to the same URL",
      pathname: "/question/1",
      state: null,
      popCount: 0,
      initCount: 0,
    },
  ])(
    "cancels formula requests on $name",
    async ({ pathname, state, popCount, initCount }) => {
      const store = getMainStore();
      const dispatch = jest.fn(store.dispatch);
      const runningMutations = jest.spyOn(
        metabotApi.util,
        "getRunningMutationsThunk",
      );

      locationChanged(loc(), loc({ pathname, state }), {}, "POP")(dispatch);
      const actions = await Promise.all(
        dispatch.mock.results.map(({ value }) => value),
      );

      expect(runningMutations).toHaveBeenCalledTimes(1);
      expect(
        actions.filter(
          (action: unknown) => isAction(action) && action.type === POP_STATE,
        ),
      ).toHaveLength(popCount);
      expect(initSpy).toHaveBeenCalledTimes(initCount);
    },
  );
});

it("restores the card without a visit ID when its history entry has an invalid ID", async () => {
  const card = createMockCard();
  const store = getMainStore({ qb: createMockQueryBuilderState({ card }) });

  await store.dispatch(popState(loc({ state: { card, questionVisitId: 42 } })));

  expect(store.getState().qb.currentState?.card).toEqual(card);
  expect(store.getState().qb.currentState?.questionVisitId).toBeUndefined();
});
