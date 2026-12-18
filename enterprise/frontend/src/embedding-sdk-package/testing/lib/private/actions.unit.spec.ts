import type { HttpActionPagesTarget } from "embedding-sdk-bundle/lib/query-http-action";
import {
  LINEAR_PROJECTS,
  createActionStore,
} from "embedding-sdk-bundle/test/mocks/http-action";

import type { ActionParameters } from "./action-parameters";
import { createActionHandlers } from "./actions";

const FIRST_PAGE = { end_cursor: "c-1", has_next_page: true };
const LAST_PAGE = { end_cursor: "c-2", has_next_page: false };

const READ = { definition: LINEAR_PROJECTS, parameters: { first: 50 } };

const LIST: HttpActionPagesTarget = {
  ...READ,
  listId: "projects",
  getNextParams: ({ end_cursor, has_next_page }) =>
    has_next_page === true ? { first: 50, after: end_cursor } : null,
};

function setup() {
  const respond = jest.fn(async ({ after }: ActionParameters) => {
    if (after === undefined) {
      return FIRST_PAGE;
    }
    if (after === "c-1") {
      return LAST_PAGE;
    }
    throw new Error("No such page");
  });
  const handlers = createActionHandlers([
    { definition: LINEAR_PROJECTS, respond },
  ]);
  const store = createActionStore();

  return { handlers, respond, store, state: store.getState() };
}

describe("createActionHandlers", () => {
  it("answers a read from the mock, and the same read again from memory until a refetch", async () => {
    const { handlers, respond, store, state } = setup();

    await handlers.queryHttpAction(store)(READ).promise;
    await handlers.queryHttpAction(store)(READ).promise;

    expect(handlers.getHttpActionReadSelector(READ)(state)).toEqual({
      data: {
        result: FIRST_PAGE,
        fetchedAt: expect.any(Number),
        ttlSeconds: 3600,
      },
      error: undefined,
      isFetching: false,
    });
    expect(respond).toHaveBeenCalledTimes(1);

    await handlers.queryHttpAction(store)({ ...READ, refetch: true }).promise;

    expect(respond).toHaveBeenCalledTimes(2);
  });

  it("keeps the error of a read that the mock rejects, without data", async () => {
    const { handlers, store, state } = setup();
    const read = { ...READ, parameters: { first: 50, after: "c-9" } };

    await handlers.queryHttpAction(store)(read).promise;

    expect(handlers.getHttpActionReadSelector(read)(state)).toEqual({
      data: null,
      error: new Error("No such page"),
      isFetching: false,
    });
  });

  it("reads a list's first page, then the next one forward, and shares each page with the reads of its parameters", async () => {
    const { handlers, respond, store, state } = setup();

    await handlers.queryHttpActionPages(store)(LIST).promise;
    await handlers.queryHttpActionPages(store)({
      ...LIST,
      direction: "forward",
    }).promise;
    await handlers.queryHttpAction(store)(READ).promise;

    expect(handlers.getHttpActionPagesSelector(LIST)(state).data).toEqual({
      pages: [
        expect.objectContaining({ result: FIRST_PAGE }),
        expect.objectContaining({ result: LAST_PAGE }),
      ],
      pageParams: [{ first: 50 }, { first: 50, after: "c-1" }],
    });
    expect(respond.mock.calls).toEqual([
      [{ first: 50 }],
      [{ first: 50, after: "c-1" }],
    ]);
  });
});
