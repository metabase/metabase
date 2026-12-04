import { act, render } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ReactNode } from "react";

import { screen, waitFor, within } from "__support__/ui";
import {
  queryHttpAction,
  watchHttpAction,
} from "embedding-sdk-bundle/lib/query-http-action";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { mockDataAppAction } from "embedding-sdk-package/data-apps/public/testing/data-app-actions";
import { MetabaseTestProvider } from "embedding-sdk-package/testing/components/MetabaseTestProvider";
import { Api } from "metabase/api";
import { defer } from "metabase/utils/promise";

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

const getNextCursor = (lastPage: ProjectsPage): ProjectsParams | null =>
  lastPage.has_next_page === true && lastPage.end_cursor !== undefined
    ? { first: 50, after: lastPage.end_cursor }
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

  it("joins a page in flight", async () => {
    const firstPage = defer<ExecuteResponse>();
    const { rerender } = setup(<ProjectsPager label="first" />, {
      upstream: ({ after }) =>
        after === undefined ? firstPage.promise : THREE_PAGES[after],
    });
    await waitFor(() => expect(getRequestCount()).toBe(1));

    rerender(
      <>
        <ProjectsPager label="first" />
        <ProjectsPager label="second" />
      </>,
    );
    firstPage.resolve(THREE_PAGES[""]);

    await waitFor(() => expect(getPages("first")).toHaveTextContent('["c-1"]'));
    expect(getPages("second")).toHaveTextContent('["c-1"]');
    expect(getRequestCount()).toBe(1);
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

  it.each<[string, ExecuteResponse, string]>([
    [
      "not-cacheable",
      {
        status: 400,
        body: {
          message: "This action doesn't cache its result.",
          "error-code": "not-cacheable",
        },
      },
      '"errorCode":"not-cacheable"',
    ],
    [
      "a 429 with Retry-After",
      {
        status: 429,
        body: { message: "Too many", "error-code": "too-many-requests" },
        headers: { "Retry-After": "540" },
      },
      '"retryAfter":540',
    ],
    [
      "upstream-rejected from GraphQL errors",
      {
        status: 502,
        body: {
          message: "The service rejected the request.",
          "error-code": "upstream-rejected",
          "upstream-status": 200,
        },
      },
      '"errorCode":"upstream-rejected","upstreamStatus":200',
    ],
  ])(
    "keeps the pages it has when a page fails with %s, and sets error",
    async (_name, failure, shownError) => {
      setup(<ProjectsPager />, {
        upstream: ({ after = "" }) =>
          after === "c-2" ? failure : THREE_PAGES[after],
      });
      await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
      await clickPager("next");
      await waitFor(() =>
        expect(getPages()).toHaveTextContent('["c-1","c-2"]'),
      );

      await clickPager("next");

      await waitFor(() =>
        expect(getPager().getByTestId("error")).toHaveTextContent(shownError),
      );
      expect(getPages()).toHaveTextContent('["c-1","c-2"]');
      expect(getPager().getByTestId("status")).toHaveTextContent("idle");
    },
  );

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

  it("releases a page that refetch reads twice, when getNextParams repeats it", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const { rerender, store } = setup(
      <ProjectsPager getNextParams={() => ({ first: 50 })} />,
      { upstream: byCursor(THREE_PAGES) },
    );
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-1"]'));
    await clickPager("refetch");
    await waitFor(() => expect(getRequestCount()).toBe(3));
    await waitFor(() =>
      expect(getPager().getByTestId("fetching")).toHaveTextContent("idle"),
    );

    rerender(null);
    act(() => jest.advanceTimersByTime(301_000));

    expect(getReadEntries(store)).toHaveLength(0);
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

  it("answers useActionInfiniteQuery from a mockDataAppAction", async () => {
    // The test provider installs its own bundle, and refuses to replace one.
    delete window.METABASE_EMBEDDING_SDK_BUNDLE;
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) =>
      after === undefined
        ? { end_cursor: "c-1", has_next_page: true }
        : { end_cursor: "c-2", has_next_page: false },
    );

    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsPager />
      </MetabaseTestProvider>,
    );
    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1"]'));
    await clickPager("next");

    await waitFor(() => expect(getPages()).toHaveTextContent('["c-1","c-2"]'));
    expect(getPager().getByTestId("has-next")).toHaveTextContent("false");
    expect(linearProjects.calls()).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
    ]);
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
};

function ProjectsPager({
  label = "pager",
  definition = LINEAR_PROJECTS,
  params = { first: 50 },
  getNextParams = getNextCursor,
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
  } = useActionInfiniteQuery(definition, { params, getNextParams });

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
    bundleExports = { queryHttpAction, watchHttpAction, getLoginStatus },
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
