import { act } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { type ReactNode, useEffect, useState } from "react";

import { screen, waitFor, within } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import {
  getHttpActionReadSelector,
  queryHttpAction,
} from "embedding-sdk-bundle/lib/query-http-action";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { Api } from "metabase/api";
import { defer } from "metabase/utils/promise";

import type { UseActionInfiniteQueryOptions } from "./types";
import { useActionInfiniteQuery } from "./use-action-infinite-query";

// The data app schema's entry for an HTTP action that caches, as the schema generator writes it.
const LINEAR_PROJECTS = {
  type: "http-action",
  entityId: "linearProjects0000001",
  name: "linearProjects",
  parameters: {
    first: {
      type: "integer",
      jsType: "number",
      required: true,
    },
    after: {
      type: "string",
      jsType: "string",
    },
  },
  result: {
    end_cursor: {
      type: "string",
      jsType: "string",
    },
    has_next_page: {
      type: "boolean",
      jsType: "boolean",
    },
  },
  cache: {
    ttlSeconds: 300,
  },
} as const;

const LINEAR_PROJECTS_FOR_AN_HOUR = {
  ...LINEAR_PROJECTS,
  cache: { ttlSeconds: 3600 },
} as const;

const EXECUTE_PATH = `path:/api/action/${LINEAR_PROJECTS.entityId}/execute`;

type ProjectsParams = { first: number; after?: string };

type ProjectsPage = { end_cursor?: string; has_next_page?: boolean };

type ExecuteResponse = {
  status: number;
  body: Record<string, unknown>;
  headers?: Record<string, string>;
};

type Upstream = (
  params: ProjectsParams,
) => ExecuteResponse | Promise<ExecuteResponse>;

const cachedPage = (
  page: ProjectsPage,
  { age = 0, ttl = 300 }: { age?: number; ttl?: number } = {},
): ExecuteResponse => ({
  status: 200,
  body: page,
  headers: {
    "X-Metabase-Result-Age": String(age),
    "X-Metabase-Result-TTL": String(ttl),
  },
});

// Each page by the cursor it is read after; the first page has none.
const THREE_PAGES: Record<string, ExecuteResponse> = {
  "": cachedPage({ end_cursor: "c-1", has_next_page: true }),
  "c-1": cachedPage({ end_cursor: "c-2", has_next_page: true }),
  "c-2": cachedPage({ end_cursor: "c-3", has_next_page: false }),
};

const byCursor =
  (pages: Record<string, ExecuteResponse>): Upstream =>
  ({ after = "" }) => {
    const page = pages[after];
    if (page === undefined) {
      throw new Error(`No page after "${after}"`);
    }
    return page;
  };

const FOUR_PAGES: Record<string, ExecuteResponse> = {
  ...THREE_PAGES,
  "c-2": cachedPage({ end_cursor: "c-3", has_next_page: true }),
  "c-3": cachedPage({ end_cursor: "c-4", has_next_page: false }),
};

// The second page's cursor leads back to the first page, as a broken upstream's might.
const CYCLING_PAGES: Record<string, ExecuteResponse> = {
  "c-0": cachedPage({ end_cursor: "c-1", has_next_page: true }),
  "c-1": cachedPage({ end_cursor: "c-0", has_next_page: true }),
};

// Every page has a next one: "c-1" after the first, "c-2" after "c-1", and so on.
const endlessPages: Upstream = ({ after = "c-0" }) =>
  cachedPage({
    end_cursor: `c-${Number(after.slice("c-".length)) + 1}`,
    has_next_page: true,
  });

const TOO_MANY_REQUESTS: ExecuteResponse = {
  status: 429,
  body: { message: "Too many", "error-code": "too-many-requests" },
  headers: { "Retry-After": "540" },
};

const getNextCursor = (lastPage: ProjectsPage): ProjectsParams | null =>
  lastPage.has_next_page === true && lastPage.end_cursor !== undefined
    ? { first: 50, after: lastPage.end_cursor }
    : null;

const getNextCursorReordered = (
  lastPage: ProjectsPage,
): ProjectsParams | null =>
  lastPage.has_next_page === true && lastPage.end_cursor !== undefined
    ? { after: lastPage.end_cursor, first: 50 }
    : null;

describe("useActionInfiniteQuery", () => {
  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("loads the first page, then the next on fetchNextPage", async () => {
    setup(<ProjectsPager />, { upstream: byCursor(THREE_PAGES) });

    expect(getPager().getByTestId("status")).toHaveTextContent("loading");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    expect(getPager().getByTestId("status")).toHaveTextContent("idle");
    expect(getPager().getByTestId("has-next")).toHaveTextContent("true");

    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    await clickPager("next");
    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
    );
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50, after: "c-1" }, read: true },
      { parameters: { first: 50, after: "c-2" }, read: true },
    ]);
  });

  it.each([
    ["null", null],
    ["undefined", undefined],
  ])(
    "has no next page when getNextParams returns %s",
    async (_name, noNextParams) => {
      setup(
        <ProjectsPager
          getNextParams={(lastPage) => getNextCursor(lastPage) ?? noNextParams}
        />,
        { upstream: byCursor(THREE_PAGES) },
      );
      await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
      await clickPager("next");
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2"]'),
      );
      await clickPager("next");
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );

      expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
      await clickPager("next");
      expect(getRequestCount()).toBe(3);
    },
  );

  it("passes getNextParams the last page and every page so far", async () => {
    const getNextParams = jest.fn(
      (lastPage: ProjectsPage, _pages: ProjectsPage[]) =>
        getNextCursor(lastPage),
    );
    setup(<ProjectsPager getNextParams={getNextParams} />, {
      upstream: byCursor(THREE_PAGES),
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    expect(getNextParams).toHaveBeenLastCalledWith(
      { end_cursor: "c-2", has_next_page: true },
      [
        { end_cursor: "c-1", has_next_page: true },
        { end_cursor: "c-2", has_next_page: true },
      ],
    );
  });

  it("serves pages already read from memory", async () => {
    const { rerender } = setup(<ProjectsPager label="first" />, {
      upstream: byCursor(THREE_PAGES),
    });
    await waitFor(() => expect(getPages("first")).toHaveTextContent('["c-1"]'));
    await clickPager("next", "first");
    await waitFor(() =>
      expect(getPages("first")).toHaveTextContent('["c-1","c-2"]'),
    );

    rerender(
      <>
        <ProjectsPager label="first" />
        <ProjectsPager label="second" params={{ first: 50 }} />
      </>,
    );
    await waitFor(() =>
      expect(getPages("second")).toHaveTextContent('["c-1"]'),
    );
    await clickPager("next", "second");

    await waitFor(() =>
      expect(getPages("second")).toHaveTextContent('["c-1","c-2"]'),
    );
    expect(getRequestCount()).toBe(2);
  });

  it("loads one page when fetchNextPage is called again while it loads", async () => {
    const secondPage = defer<ExecuteResponse>();
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-1" ? secondPage.promise : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));

    await clickPager("next twice");
    await waitFor(() => expect(getRequestCount()).toBe(2));
    expect(getPager().getByTestId("fetching")).toHaveTextContent("fetching");
    await clickPager("next");
    secondPage.resolve(THREE_PAGES["c-1"]);

    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    expect(getPager().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getRequestCount()).toBe(2);
  });

  it("keeps the pages it has when a page fails, and sets error", async () => {
    const notCacheable: ExecuteResponse = {
      status: 400,
      body: {
        message: "This action doesn't cache its result.",
        "error-code": "not-cacheable",
      },
    };
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-2" ? notCacheable : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    await clickPager("next");

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        '"errorCode":"not-cacheable"',
      ),
    );
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');
    expect(getPager().getByTestId("status")).toHaveTextContent("idle");
  });

  it("reads a failed page again on fetchNextPage", async () => {
    const responses = [
      { status: 500, body: { message: "Upstream down" } },
      THREE_PAGES["c-1"],
    ];
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-1"
          ? (responses.shift() ?? noResponse())
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );

    await clickPager("next");

    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    expect(getPager().getByTestId("error")).toHaveTextContent("null");
    expect(getRequestCount()).toBe(3);
  });

  it("reads a page that failed in a refetch again on fetchNextPage, though it held an earlier result", async () => {
    const secondPages: ExecuteResponse[] = [];
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-1" && secondPages.length > 0
          ? (secondPages.shift() ?? noResponse())
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    secondPages.push(TOO_MANY_REQUESTS);
    await clickPager("refetch");
    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        '"errorCode":"too-many-requests"',
      ),
    );
    await waitForRequestsToSettle();
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');
    expect(getPager().getByTestId("has-next")).toHaveTextContent("true");

    await clickPager("next");

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent("null"),
    );
    await waitForRequestsToSettle();
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');
    expect(getRequestCount()).toBe(5);

    await clickPager("next");

    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
    );
    expect(getRequestBodies().slice(2)).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50, after: "c-1" }, read: true },
      { parameters: { first: 50, after: "c-1" }, read: true },
      { parameters: { first: 50, after: "c-2" }, read: true },
    ]);
  });

  it("joins a second fetchNextPage while a page that failed in a refetch is read again", async () => {
    const secondPage = defer<ExecuteResponse>();
    const secondPages: (ExecuteResponse | Promise<ExecuteResponse>)[] = [];
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-1" && secondPages.length > 0
          ? (secondPages.shift() ?? noResponse())
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    secondPages.push(TOO_MANY_REQUESTS, secondPage.promise);
    await clickPager("refetch");
    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        '"errorCode":"too-many-requests"',
      ),
    );
    await waitForRequestsToSettle();

    await clickPager("next");
    await waitFor(() => expect(getRequestCount()).toBe(5));
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("fetching"),
    );
    await clickPager("next");
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');
    secondPage.resolve(THREE_PAGES["c-1"]);

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent("null"),
    );
    await waitForRequestsToSettle();
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');
    expect(getRequestBodies().slice(4)).toEqual([
      { parameters: { first: 50, after: "c-1" }, read: true },
    ]);

    await clickPager("next");

    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
    );
    expect(getRequestBodies().slice(4)).toEqual([
      { parameters: { first: 50, after: "c-1" }, read: true },
      { parameters: { first: 50, after: "c-2" }, read: true },
    ]);
  });

  it("reads the next page while an earlier page loads again for another reader", async () => {
    const firstPageAgain = defer<ExecuteResponse>();
    const firstPages: (ExecuteResponse | Promise<ExecuteResponse>)[] = [];
    const { rerender } = setup(<ProjectsPager label="first" />, {
      upstream: ({ after = "" }) =>
        after === "" && firstPages.length > 0
          ? (firstPages.shift() ?? noResponse())
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages("first")).toHaveTextContent('["c-1"]'));
    await clickPager("next", "first");
    await waitFor(() =>
      expect(getPages("first")).toHaveTextContent('["c-1","c-2"]'),
    );
    rerender(
      <>
        <ProjectsPager label="first" />
        <ProjectsPager label="second" />
      </>,
    );
    await waitFor(() =>
      expect(getPages("second")).toHaveTextContent('["c-1"]'),
    );

    firstPages.push(firstPageAgain.promise);
    await clickPager("refetch", "second");
    await waitFor(() =>
      expect(getPager("first").getByTestId("fetching")).toHaveTextContent(
        "fetching",
      ),
    );
    await clickPager("next", "first");

    await waitFor(() =>
      expect(getPages("first")).toHaveTextContent('["c-1","c-2","c-3"]'),
    );
    firstPageAgain.resolve(THREE_PAGES[""]);
    await waitForRequestsToSettle();
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50, after: "c-1" }, read: true },
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50, after: "c-2" }, read: true },
    ]);
  });

  it("refetch reads every page again in order, with the cursors of the pages it reads", async () => {
    let pages = THREE_PAGES;
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) => byCursor(pages)({ first: 50, after }),
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    pages = {
      "": cachedPage({ end_cursor: "d-1", has_next_page: true }),
      "d-1": cachedPage({ end_cursor: "d-2", has_next_page: true }),
    };
    await clickPager("refetch");

    await waitFor(() => expect(getPages()).toHaveTextContent('["d-1","d-2"]'));
    expect(getPager().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getRequestBodies().slice(2)).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50, after: "d-1" }, read: true },
    ]);
  });

  it("refetch reads a later page that memory holds", async () => {
    const secondRead = defer<ExecuteResponse>();
    const secondPages = [THREE_PAGES["c-1"], secondRead.promise];
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) =>
        after === "c-1"
          ? (secondPages.shift() ?? noResponse())
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    await clickPager("refetch");
    await waitFor(() => expect(getRequestCount()).toBe(4));
    expect(getPager().getByTestId("fetching")).toHaveTextContent("fetching");
    expect(getPager().getByTestId("status")).toHaveTextContent("idle");
    expect(getPages()).toHaveTextContent('["c-1","c-2"]');

    secondRead.resolve(
      cachedPage({ end_cursor: "c-2-refreshed", has_next_page: false }),
    );

    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2-refreshed"]'),
    );
    expect(getPager().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
  });

  it("refetch stops at a page that fails, and keeps the pages before it", async () => {
    let pages: Record<string, ExecuteResponse> = THREE_PAGES;
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) => byCursor(pages)({ first: 50, after }),
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    await clickPager("next");
    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
    );

    pages = {
      "": cachedPage({ end_cursor: "d-1", has_next_page: true }),
      "d-1": { status: 500, body: { message: "Upstream down" } },
    };
    await clickPager("refetch");

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );
    expect(getPages()).toHaveTextContent('["d-1"]');
    expect(getRequestCount()).toBe(5);
  });

  it("refetch({ fresh: true }) sends fresh: true for every page", async () => {
    setup(<ProjectsPager />, { upstream: byCursor(THREE_PAGES) });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    await clickPager("refetch fresh");

    await waitFor(() => expect(getRequestCount()).toBe(4));
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
    );
    expect(getRequestBodies().slice(2)).toEqual([
      { parameters: { first: 50 }, read: true, fresh: true },
      { parameters: { first: 50, after: "c-1" }, read: true, fresh: true },
    ]);
  });

  // With fetchAllPages, a pager reads the third page by itself, and a refetch reads all three again.
  const PAGING_MODES = [
    { fetchAllPages: false, shownPages: '["c-1","c-2"]', pageCount: 2 },
    { fetchAllPages: true, shownPages: '["c-1","c-2","c-3"]', pageCount: 3 },
  ];

  it.each(PAGING_MODES)(
    "keeps refetch the same across a refetch that reads the same pages, so an effect keyed on it reads once, with fetchAllPages $fetchAllPages",
    async ({ fetchAllPages, shownPages, pageCount }) => {
      const refetches: unknown[] = [];
      setup(
        <StaleProjectsPager
          refetches={refetches}
          fetchAllPages={fetchAllPages}
        />,
        { upstream: byCursor(THREE_PAGES) },
      );
      await waitFor(() => expect(getPages()).toHaveTextContent('"c-1"'));
      await clickPager("next");
      await waitFor(() => expect(getPages()).toHaveTextContent(shownPages));
      const refetch = refetches.at(-1);

      await clickPager("stale");

      await waitFor(() => expect(getRequestCount()).toBe(2 * pageCount));
      await waitFor(() =>
        expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
      );
      expect(refetches.at(-1)).toBe(refetch);
      expect(getRequestCount()).toBe(2 * pageCount);
    },
  );

  it.each(PAGING_MODES)(
    "keeps refetch and fetchNextPage the same across renders with an inline getNextParams and params, so an effect keyed on refetch reads once, with fetchAllPages $fetchAllPages",
    async ({ fetchAllPages, shownPages, pageCount }) => {
      const renders: PagerRender[] = [];
      setup(
        <InlineProjectsPager renders={renders} fetchAllPages={fetchAllPages} />,
        { upstream: byCursor(THREE_PAGES) },
      );
      await waitFor(() => expect(getPages()).toHaveTextContent('"c-1"'));
      await clickPager("next");
      await waitFor(() => expect(getPages()).toHaveTextContent(shownPages));
      const firstRender = renders.at(-1);

      await clickPager("render again");
      expect(renders.at(-1)?.refetch).toBe(firstRender?.refetch);
      expect(renders.at(-1)?.fetchNextPage).toBe(firstRender?.fetchNextPage);
      expect(renders.at(-1)?.pages).toBe(firstRender?.pages);
      await clickPager("stale");

      await waitFor(() => expect(getRequestCount()).toBe(2 * pageCount));
      await waitFor(() =>
        expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
      );
      expect(renders.at(-1)?.refetch).toBe(firstRender?.refetch);
      expect(renders.at(-1)?.fetchNextPage).toBe(firstRender?.fetchNextPage);
      expect(getRequestCount()).toBe(2 * pageCount);
    },
  );

  it.each(PAGING_MODES)(
    "refetches with the getNextParams of the last render, with fetchAllPages $fetchAllPages",
    async ({ fetchAllPages, shownPages, pageCount }) => {
      setup(
        <InlineProjectsPager renders={[]} fetchAllPages={fetchAllPages} />,
        { upstream: byCursor(THREE_PAGES) },
      );
      await waitFor(() => expect(getPages()).toHaveTextContent('"c-1"'));
      await clickPager("next");
      await waitFor(() => expect(getPages()).toHaveTextContent(shownPages));

      await clickPager("end the list");
      await clickPager("refetch");

      await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
      expect(getRequestBodies().slice(pageCount)).toEqual([
        { parameters: { first: 50 }, read: true },
      ]);
    },
  );

  it("reads a failed page once from an effect keyed on fetchNextPage, with an inline getNextParams", async () => {
    setup(<InlineProjectsPager renders={[]} />, {
      upstream: ({ after = "" }) =>
        after === "c-1"
          ? { status: 500, body: { message: "Upstream down" } }
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));

    await clickPager("in view");

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
    );
    expect(getRequestCount()).toBe(2);
  });

  it("reads a page that failed while it read every page once more from an effect keyed on fetchNextPage, with an inline getNextParams", async () => {
    setup(<InlineProjectsPager renders={[]} fetchAllPages />, {
      upstream: ({ after = "" }) =>
        after === "c-1"
          ? { status: 500, body: { message: "Upstream down" } }
          : THREE_PAGES[after],
    });
    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );
    await waitFor(() => expect(getRequestCount()).toBe(2));

    await clickPager("in view");

    await waitFor(() => expect(getRequestCount()).toBe(3));
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
    );
    expect(getPager().getByTestId("error")).toHaveTextContent("Upstream down");
    expect(getRequestCount()).toBe(3);
  });

  it("sets fetchedAt to the oldest page's", async () => {
    const sentBy = Date.now();
    setup(<ProjectsPager />, {
      upstream: byCursor({
        "": cachedPage({ end_cursor: "c-1", has_next_page: true }, { age: 10 }),
        "c-1": cachedPage(
          { end_cursor: "c-2", has_next_page: false },
          { age: 200 },
        ),
      }),
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    const receivedBy = Date.now();

    const fetchedAt = Number(getPager().getByTestId("fetched-at").textContent);
    expect(fetchedAt).toBeGreaterThanOrEqual(sentBy - 200_000);
    expect(fetchedAt).toBeLessThanOrEqual(receivedBy - 200_000);
  });

  it("starts again from the first page when its params change", async () => {
    const { rerender } = setup(<ProjectsPager />, {
      upstream: ({ first, after = "" }) =>
        first === 10
          ? cachedPage({ end_cursor: "e-1", has_next_page: false })
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    rerender(<ProjectsPager params={{ first: 10 }} />);

    await waitFor(() => expect(getPages()).toHaveTextContent('["e-1"]'));
    expect(getRequestBodies().at(-1)).toEqual({
      parameters: { first: 10 },
      read: true,
    });
  });

  it("releases every page's subscription on unmount", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const { rerender, store } = setup(
      <ProjectsPager definition={LINEAR_PROJECTS_FOR_AN_HOUR} />,
      {
        upstream: byCursor({
          "": cachedPage(
            { end_cursor: "c-1", has_next_page: true },
            {
              ttl: 3600,
            },
          ),
          "c-1": cachedPage(
            { end_cursor: "c-2", has_next_page: false },
            {
              ttl: 3600,
            },
          ),
        }),
      },
    );
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    await clickPager("refetch");
    await waitFor(() => expect(getRequestCount()).toBe(4));
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
    );

    rerender(null);
    act(() => jest.advanceTimersByTime(299_000));
    expect(getReadEntries(store)).toHaveLength(2);

    act(() => jest.advanceTimersByTime(2_000));
    expect(getReadEntries(store)).toHaveLength(0);
  });

  it("releases the pages of params it no longer reads", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const { rerender, store } = setup(<ProjectsPager />, {
      upstream: ({ first, after = "" }) =>
        first === 10
          ? cachedPage({ end_cursor: "e-1", has_next_page: false })
          : THREE_PAGES[after],
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));

    rerender(<ProjectsPager params={{ first: 10 }} />);
    await waitFor(() => expect(getPages()).toHaveTextContent('["e-1"]'));
    act(() => jest.advanceTimersByTime(301_000));

    expect(getReadEntries(store)).toHaveLength(1);
  });

  it("ends the list at a page whose parameters repeat an earlier page's, with their keys in any order", async () => {
    setup(
      <ProjectsPager
        params={{ first: 50, after: "c-0" }}
        getNextParams={getNextCursorReordered}
      />,
      { upstream: byCursor(CYCLING_PAGES) },
    );
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-0"]'));
    expect(getPager().getByTestId("has-next")).toHaveTextContent("false");

    await clickPager("next");
    await waitForRequestsToSettle();

    expect(getPages()).toHaveTextContent('["c-1","c-0"]');
    expect(getRequestCount()).toBe(2);
  });

  it("refetch stops at a page whose parameters repeat", async () => {
    let pages: Record<string, ExecuteResponse> = THREE_PAGES;
    setup(<ProjectsPager />, {
      upstream: ({ after = "" }) => byCursor(pages)({ first: 50, after }),
    });
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    await clickPager("next");
    await waitFor(() =>
      expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
    );

    pages = {
      "": cachedPage({ end_cursor: "c-1", has_next_page: true }),
      "c-1": cachedPage({ end_cursor: "c-1", has_next_page: true }),
    };
    await clickPager("refetch");

    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-1"]'));
    await waitForRequestsToSettle();
    expect(getPager().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
    expect(getRequestCount()).toBe(5);
  });

  it("reads nothing while enabled is false, and the first page once it is true", async () => {
    const { rerender, store } = setup(<ProjectsPager enabled={false} />, {
      upstream: byCursor(THREE_PAGES),
    });

    expect(getPager().getByTestId("status")).toHaveTextContent("idle");
    await clickPager("next");
    await clickPager("refetch");
    expect(getPages()).toHaveTextContent("[]");
    expect(getPager().getByTestId("status")).toHaveTextContent("idle");
    expect(getReadEntries(store)).toHaveLength(0);
    expect(getRequestCount()).toBe(0);

    rerender(<ProjectsPager enabled />);

    expect(getPager().getByTestId("status")).toHaveTextContent("loading");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
    ]);
  });

  it("reads when enabled is left out", async () => {
    setup(<ProjectsPager enabled={undefined} />, {
      upstream: byCursor(THREE_PAGES),
    });

    expect(getPager().getByTestId("status")).toHaveTextContent("loading");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    expect(getRequestCount()).toBe(1);
  });

  it("takes only a definition with a cache", () => {
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    const { cache: _cache, ...uncachedProjects } = LINEAR_PROJECTS;

    function UncachedPager() {
      // @ts-expect-error a read takes only a schema entry with a cache
      useActionInfiniteQuery(uncachedProjects, {
        params: { first: 50 },
        getNextParams: () => null,
      });
      return null;
    }

    expect(() => setup(<UncachedPager />)).toThrow(
      'The HTTP action "linearProjects" has no cache, so useActionInfiniteQuery can\'t read it',
    );
    expect(getRequestCount()).toBe(0);
  });

  it("shows an error when the bundle has no queryHttpAction", async () => {
    setup(<ProjectsPager />, { bundleExports: { getLoginStatus } });

    await waitFor(() =>
      expect(getPager().getByTestId("error")).toHaveTextContent(
        "This Metabase instance can't run useActionInfiniteQuery",
      ),
    );
    expect(getRequestCount()).toBe(0);
  });

  describe("fetchAllPages", () => {
    it.each([false, undefined])(
      "reads one page at a time when fetchAllPages is %s",
      async (fetchAllPages) => {
        setup(<ProjectsPager fetchAllPages={fetchAllPages} />, {
          upstream: byCursor(THREE_PAGES),
        });
        await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
        await waitForRequestsToSettle();

        expect(getPages()).toHaveTextContent('["c-1"]');
        expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
        expect(getRequestCount()).toBe(1);
      },
    );

    it("reads each next page as soon as the one before it arrives, until there is none", async () => {
      const secondPage = defer<ExecuteResponse>();
      setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) =>
          after === "c-1" ? secondPage.promise : THREE_PAGES[after],
      });

      await waitFor(() => expect(getRequestCount()).toBe(2));
      expect(getPages()).toHaveTextContent('["c-1"]');
      expect(getPager().getByTestId("fetching")).toHaveTextContent("fetching");
      secondPage.resolve(THREE_PAGES["c-1"]);

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle");
      expect(getRequestBodies()).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-2" }, read: true },
      ]);
    });

    it("stops at a page that fails, and goes on once fetchNextPage reads it", async () => {
      const secondPages = [TOO_MANY_REQUESTS, THREE_PAGES["c-1"]];
      const { rerender } = setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) =>
          after === "c-1"
            ? (secondPages.shift() ?? noResponse())
            : THREE_PAGES[after],
      });

      await waitFor(() =>
        expect(getPager().getByTestId("error")).toHaveTextContent(
          '"errorCode":"too-many-requests"',
        ),
      );
      rerender(<ProjectsPager fetchAllPages />);
      await waitForRequestsToSettle();
      expect(getPages()).toHaveTextContent('["c-1"]');
      expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
      expect(getRequestCount()).toBe(2);

      await clickPager("next");

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      expect(getPager().getByTestId("error")).toHaveTextContent("null");
      expect(getRequestBodies()).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-2" }, read: true },
      ]);
    });

    it("stops at pageLimit with a next page left, and fetchNextPage reads one page past it", async () => {
      setup(<ProjectsPager fetchAllPages={{ pageLimit: 2 }} />, {
        upstream: byCursor(FOUR_PAGES),
      });

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2"]'),
      );
      await waitForRequestsToSettle();
      expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
      expect(getRequestCount()).toBe(2);

      await clickPager("next");

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
      expect(getRequestCount()).toBe(3);
    });

    it("takes a pageLimit of 1", async () => {
      setup(<ProjectsPager fetchAllPages={{ pageLimit: 1 }} />, {
        upstream: byCursor(THREE_PAGES),
      });

      await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
      await waitForRequestsToSettle();
      expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
      expect(getRequestCount()).toBe(1);
    });

    it("stops at 20 pages when fetchAllPages is true", async () => {
      const twentyCursors = Array.from(
        { length: 20 },
        (_, index) => `c-${index + 1}`,
      );
      setup(<ProjectsPager fetchAllPages />, { upstream: endlessPages });

      await waitFor(() =>
        expect(getPages()).toHaveTextContent(JSON.stringify(twentyCursors)),
      );
      await waitForRequestsToSettle();
      expect(getPages()).toHaveTextContent(JSON.stringify(twentyCursors));
      expect(getPager().getByTestId("has-next")).toHaveTextContent("true");
      expect(getRequestCount()).toBe(20);
    });

    it.each([0, -1, 2.5, Number.NaN])(
      "refuses a pageLimit of %s",
      (pageLimit) => {
        jest.spyOn(console, "error").mockImplementation(() => undefined);

        expect(() =>
          setup(<ProjectsPager fetchAllPages={{ pageLimit }} />),
        ).toThrow(
          "useActionInfiniteQuery: fetchAllPages.pageLimit must be a whole number of at least 1.",
        );
        expect(getRequestCount()).toBe(0);
      },
    );

    it("reads every page again after refetch, then goes on past the pages it held", async () => {
      let pages = THREE_PAGES;
      setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) => byCursor(pages)({ first: 50, after }),
      });
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );

      pages = {
        "": cachedPage({ end_cursor: "d-1", has_next_page: true }),
        "d-1": cachedPage({ end_cursor: "d-2", has_next_page: true }),
        "d-2": cachedPage({ end_cursor: "d-3", has_next_page: true }),
        "d-3": cachedPage({ end_cursor: "d-4", has_next_page: false }),
      };
      await clickPager("refetch");

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["d-1","d-2","d-3","d-4"]'),
      );
      await waitForRequestsToSettle();
      expect(getRequestBodies().slice(3)).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "d-1" }, read: true },
        { parameters: { first: 50, after: "d-2" }, read: true },
        { parameters: { first: 50, after: "d-3" }, read: true },
      ]);
    });

    it("reads every page from the first again when params change", async () => {
      const pagesByCursor: Record<string, ExecuteResponse> = {
        ...THREE_PAGES,
        "e-1": cachedPage({ end_cursor: "e-2", has_next_page: false }),
      };
      const { rerender } = setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ first, after }) =>
          first === 10 && after === undefined
            ? cachedPage({ end_cursor: "e-1", has_next_page: true })
            : byCursor(pagesByCursor)({ first, after }),
      });
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );

      rerender(<ProjectsPager fetchAllPages params={{ first: 10 }} />);

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["e-1","e-2"]'),
      );
      await waitForRequestsToSettle();
      expect(getRequestBodies().slice(3)).toEqual([
        { parameters: { first: 10 }, read: true },
        { parameters: { first: 50, after: "e-1" }, read: true },
      ]);
    });

    it("reads nothing while enabled is false, and every page once it is true", async () => {
      const { rerender } = setup(
        <ProjectsPager fetchAllPages enabled={false} />,
        { upstream: byCursor(THREE_PAGES) },
      );
      await waitForRequestsToSettle();
      expect(getRequestCount()).toBe(0);

      rerender(<ProjectsPager fetchAllPages enabled />);

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getRequestCount()).toBe(3);
    });

    it("ends the reading at a page whose parameters repeat", async () => {
      setup(
        <ProjectsPager
          fetchAllPages
          params={{ first: 50, after: "c-0" }}
          getNextParams={getNextCursorReordered}
        />,
        { upstream: byCursor(CYCLING_PAGES) },
      );

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-0"]'),
      );
      await waitForRequestsToSettle();
      expect(getPages()).toHaveTextContent('["c-1","c-0"]');
      expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
      expect(getRequestCount()).toBe(2);
    });

    it("reads each page once for two readers of the same list", async () => {
      setup(
        <>
          <ProjectsPager label="first" fetchAllPages />
          <ProjectsPager label="second" fetchAllPages />
        </>,
        { upstream: byCursor(THREE_PAGES) },
      );

      await waitFor(() =>
        expect(getPages("first")).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitFor(() =>
        expect(getPages("second")).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getRequestBodies()).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-2" }, read: true },
      ]);
    });

    it("reads on by itself once a page that failed in a refetch is read again", async () => {
      const secondPages: ExecuteResponse[] = [];
      const pagesByCursor: Record<string, ExecuteResponse> = {
        ...THREE_PAGES,
        "d-2": cachedPage({ end_cursor: "d-3", has_next_page: false }),
      };
      setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) =>
          after === "c-1" && secondPages.length > 0
            ? (secondPages.shift() ?? noResponse())
            : byCursor(pagesByCursor)({ first: 50, after }),
      });
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );

      secondPages.push(
        TOO_MANY_REQUESTS,
        cachedPage({ end_cursor: "d-2", has_next_page: true }),
      );
      await clickPager("refetch");
      await waitFor(() =>
        expect(getPager().getByTestId("error")).toHaveTextContent(
          '"errorCode":"too-many-requests"',
        ),
      );
      await waitForRequestsToSettle();
      expect(getPages()).toHaveTextContent('["c-1","c-2"]');
      expect(getRequestCount()).toBe(5);

      await clickPager("next");

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","d-2","d-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getPager().getByTestId("error")).toHaveTextContent("null");
      expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
      expect(getRequestBodies().slice(3)).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "d-2" }, read: true },
      ]);
    });

    it("reads no further page after it unmounts while a page loads", async () => {
      const secondPage = defer<ExecuteResponse>();
      const { rerender } = setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) =>
          after === "c-1" ? secondPage.promise : THREE_PAGES[after],
      });
      await waitFor(() => expect(getRequestCount()).toBe(2));

      rerender(null);
      secondPage.resolve(THREE_PAGES["c-1"]);
      await waitForRequestsToSettle();

      expect(getRequestCount()).toBe(2);
    });

    it("holds the next page back when enabled turns false while a page loads, and reads on once it is true", async () => {
      const secondPage = defer<ExecuteResponse>();
      const { rerender } = setup(<ProjectsPager fetchAllPages />, {
        upstream: ({ after = "" }) =>
          after === "c-1" ? secondPage.promise : THREE_PAGES[after],
      });
      await waitFor(() => expect(getRequestCount()).toBe(2));

      rerender(<ProjectsPager fetchAllPages enabled={false} />);
      secondPage.resolve(THREE_PAGES["c-1"]);
      await waitForRequestsToSettle();
      expect(getRequestCount()).toBe(2);

      rerender(<ProjectsPager fetchAllPages enabled />);

      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2","c-3"]'),
      );
      await waitForRequestsToSettle();
      expect(getRequestBodies()).toEqual([
        { parameters: { first: 50 }, read: true },
        { parameters: { first: 50, after: "c-1" }, read: true },
        { parameters: { first: 50, after: "c-2" }, read: true },
      ]);
    });
  });
});

type ProjectsPagerProps = {
  label?: string;
  definition?: Omit<typeof LINEAR_PROJECTS, "cache"> & {
    cache: { ttlSeconds: number };
  };
  params?: ProjectsParams;
  getNextParams?: (
    lastPage: ProjectsPage,
    pages: ProjectsPage[],
  ) => ProjectsParams | null | undefined;
  enabled?: boolean;
  fetchAllPages?: UseActionInfiniteQueryOptions<
    typeof LINEAR_PROJECTS
  >["fetchAllPages"];
};

function ProjectsPager({
  label = "pager",
  definition = LINEAR_PROJECTS,
  params = { first: 50 },
  getNextParams = getNextCursor,
  enabled,
  fetchAllPages,
}: ProjectsPagerProps) {
  const {
    pages,
    hasNextPage,
    fetchNextPage,
    isLoading,
    isFetching,
    error,
    refetch,
    fetchedAt,
  } = useActionInfiniteQuery(definition, {
    params,
    getNextParams,
    enabled,
    fetchAllPages,
  });

  function fetchNextPageTwice() {
    fetchNextPage();
    fetchNextPage();
  }

  return (
    <section aria-label={label}>
      <button onClick={() => fetchNextPage()}>next</button>
      <button onClick={fetchNextPageTwice}>next twice</button>
      <button onClick={() => refetch()}>refetch</button>
      <button onClick={() => refetch({ fresh: true })}>refetch fresh</button>
      <div data-testid="pages">
        {JSON.stringify(pages.map((page) => page.end_cursor))}
      </div>
      <div data-testid="has-next">{String(hasNextPage)}</div>
      <div data-testid="status">{isLoading ? "loading" : "idle"}</div>
      <div data-testid="fetching">{isFetching ? "fetching" : "idle"}</div>
      <div data-testid="error">
        {error === null
          ? "null"
          : JSON.stringify({ ...error.data, retryAfter: error.retryAfter })}
      </div>
      <div data-testid="fetched-at">
        {fetchedAt === null ? "null" : fetchedAt.getTime()}
      </div>
    </section>
  );
}

/** Refetches once "stale" is clicked, in an effect keyed on `refetch` as exhaustive-deps asks, and lists each `refetch`. */
function StaleProjectsPager({
  refetches,
  fetchAllPages,
}: {
  refetches: unknown[];
  fetchAllPages?: boolean;
}) {
  const [isStale, setIsStale] = useState(false);
  const { pages, fetchNextPage, isFetching, refetch } = useActionInfiniteQuery(
    LINEAR_PROJECTS,
    { params: { first: 50 }, getNextParams: getNextCursor, fetchAllPages },
  );

  useEffect(() => {
    refetches.push(refetch);
  });
  useEffect(() => {
    if (isStale) {
      void refetch();
    }
  }, [isStale, refetch]);

  return (
    <section aria-label="pager">
      <button onClick={() => fetchNextPage()}>next</button>
      <button onClick={() => setIsStale(true)}>stale</button>
      <div data-testid="pages">
        {JSON.stringify(pages.map((page) => page.end_cursor))}
      </div>
      <div data-testid="fetching">{isFetching ? "fetching" : "idle"}</div>
    </section>
  );
}

type PagerRender = { refetch: unknown; fetchNextPage: unknown; pages: unknown };

/**
 * Passes `params` and `getNextParams` inline, as apps write them, and lists the `refetch` and `fetchNextPage` of
 * each render. Once "stale" is clicked it refetches, and once "in view" is clicked it reads the next page, each in an
 * effect keyed on the function, as exhaustive-deps asks. "end the list" makes `getNextParams` give no next page.
 */
function InlineProjectsPager({
  renders,
  fetchAllPages,
}: {
  renders: PagerRender[];
  fetchAllPages?: boolean;
}) {
  const [isStale, setIsStale] = useState(false);
  const [isInView, setIsInView] = useState(false);
  const [, setRenderCount] = useState(0);
  const [isListEnded, setIsListEnded] = useState(false);
  const { pages, isFetching, error, refetch, fetchNextPage } =
    useActionInfiniteQuery(LINEAR_PROJECTS, {
      params: { first: 50 },
      getNextParams: (lastPage) =>
        !isListEnded &&
        lastPage.has_next_page === true &&
        lastPage.end_cursor !== undefined
          ? { first: 50, after: lastPage.end_cursor }
          : null,
      fetchAllPages,
    });

  useEffect(() => {
    renders.push({ refetch, fetchNextPage, pages });
  });
  useEffect(() => {
    if (isStale) {
      void refetch();
    }
  }, [isStale, refetch]);
  useEffect(() => {
    if (isInView) {
      void fetchNextPage();
    }
  }, [isInView, fetchNextPage]);

  return (
    <section aria-label="pager">
      <button onClick={() => fetchNextPage()}>next</button>
      <button onClick={() => setRenderCount((count) => count + 1)}>
        render again
      </button>
      <button onClick={() => setIsStale(true)}>stale</button>
      <button onClick={() => setIsInView(true)}>in view</button>
      <button onClick={() => setIsListEnded(true)}>end the list</button>
      <button onClick={() => refetch()}>refetch</button>
      <div data-testid="pages">
        {JSON.stringify(pages.map((page) => page.end_cursor))}
      </div>
      <div data-testid="fetching">{isFetching ? "fetching" : "idle"}</div>
      <div data-testid="error">
        {error === null ? "null" : error.data.message}
      </div>
    </section>
  );
}

const getPager = (label = "pager") =>
  within(screen.getByRole("region", { name: label }));

const getPages = (label?: string) => getPager(label).getByTestId("pages");

const clickPager = (name: string, label?: string) =>
  userEvent.click(getPager(label).getByRole("button", { name }));

const getRequestCount = () => fetchMock.callHistory.calls(EXECUTE_PATH).length;

function noResponse(): never {
  throw new Error("No response left for the HTTP action");
}

// A read's entry appears in the store as it starts, before its request does.
const getReadEntries = (store: SdkStore) =>
  Object.values(store.getState()[Api.reducerPath].queries).filter(
    (entry) => entry?.endpointName === "queryHttpAction",
  );

function getRequestBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(EXECUTE_PATH)
    .map((call) => JSON.parse(String(call.options.body)));
}

function isProjectsParams(value: unknown): value is ProjectsParams {
  return (
    typeof value === "object" &&
    value !== null &&
    "first" in value &&
    typeof value.first === "number"
  );
}

type SetupOpts = {
  upstream?: Upstream;
  bundleExports?: Partial<MetabaseEmbeddingSdkBundleExports>;
};

function setup(
  pagers: ReactNode,
  {
    upstream = noResponse,
    bundleExports = {
      queryHttpAction,
      getHttpActionReadSelector,
      getLoginStatus,
    },
  }: SetupOpts = {},
) {
  fetchMock.post(EXECUTE_PATH, ({ options }) => {
    const body: unknown = JSON.parse(String(options.body));
    const params =
      typeof body === "object" && body !== null && "parameters" in body
        ? body.parameters
        : undefined;
    if (!isProjectsParams(params)) {
      throw new Error("The read sent no parameters");
    }
    return upstream(params);
  });

  const { state } = setupSdkState();

  const { rerender, store } = renderWithSDKProviders(<>{pagers}</>, {
    metabaseEmbeddingSdkBundleExports: bundleExports,
    storeInitialState: state,
    componentProviderProps: {
      authConfig: createMockSdkConfig(),
    },
  });

  return {
    rerender: (next: ReactNode) => rerender(<>{next}</>),
    store,
  };
}
