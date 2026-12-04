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
import { MetabaseTestProvider } from "embedding-sdk-package/testing/components/MetabaseTestProvider";
import type { MetabaseActionMock } from "embedding-sdk-package/testing/lib/private/actions";
import { Api } from "metabase/api";
import { defer } from "metabase/utils/promise";

import { useActionQuery } from "./use-action-query";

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
    nodes: {
      type: "json",
      jsType: "unknown",
    },
    end_cursor: {
      type: "string",
      jsType: "string",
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

type ExecuteResponse = {
  status: number;
  body: Record<string, unknown>;
  headers?: Record<string, string>;
};

const cachedResult = (
  body: Record<string, unknown>,
  { age = 0, ttl = 300 }: { age?: number; ttl?: number } = {},
): ExecuteResponse => ({
  status: 200,
  body,
  headers: {
    "X-Metabase-Result-Age": String(age),
    "X-Metabase-Result-TTL": String(ttl),
  },
});

const PAGE = cachedResult({ end_cursor: "c-1" });
const REFRESHED_PAGE = cachedResult({ end_cursor: "c-1-refreshed" });

describe("useActionQuery", () => {
  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("serves the same parameters from memory, in any key order", async () => {
    const { rerender } = setup(
      <ProjectsReader label="first" parameters={{ first: 50, after: "c-0" }} />,
      { responses: [PAGE, REFRESHED_PAGE] },
    );
    await waitFor(() => expect(getData("first")).toHaveTextContent('"c-1"'));

    rerender(
      <>
        <ProjectsReader
          label="first"
          parameters={{ first: 50, after: "c-0" }}
        />
        <ProjectsReader
          label="second"
          parameters={{ after: "c-0", first: 50 }}
        />
      </>,
    );

    await waitFor(() => expect(getData("second")).toHaveTextContent('"c-1"'));
    expect(getRequestCount()).toBe(1);
  });

  it("shows nothing of the last parameters while it reads new ones", async () => {
    const nextPage = defer<ExecuteResponse>();
    const { rerender } = setup(
      <ProjectsReader parameters={{ first: 50, after: "c-0" }} />,
      { responses: [PAGE, nextPage.promise] },
    );
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    rerender(<ProjectsReader parameters={{ first: 50, after: "c-1" }} />);

    expect(getData()).toHaveTextContent("null");
    expect(getReader().getByTestId("fetched-at")).toHaveTextContent("null");
    expect(getReader().getByTestId("status")).toHaveTextContent("loading");

    nextPage.resolve(cachedResult({ end_cursor: "c-2" }));

    await waitFor(() => expect(getData()).toHaveTextContent("c-2"));
    expect(getReader().getByTestId("status")).toHaveTextContent("idle");
  });

  it("joins a call in flight", async () => {
    const response = defer<ExecuteResponse>();
    const { rerender } = setup(<ProjectsReader label="first" />, {
      responses: [response.promise, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getRequestCount()).toBe(1));

    rerender(
      <>
        <ProjectsReader label="first" />
        <ProjectsReader label="second" />
      </>,
    );
    response.resolve(PAGE);

    await waitFor(() => expect(getData("first")).toHaveTextContent('"c-1"'));
    expect(getData("second")).toHaveTextContent('"c-1"');
    expect(getRequestCount()).toBe(1);
  });

  it("sets fetchedAt from the age header", async () => {
    const sentBy = Date.now();
    setup(<ProjectsReader />, {
      responses: [cachedResult({ end_cursor: "c-1" }, { age: 200 })],
    });

    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    const receivedBy = Date.now();

    const fetchedAt = Number(getReader().getByTestId("fetched-at").textContent);
    expect(fetchedAt).toBeGreaterThanOrEqual(sentBy - 200_000);
    expect(fetchedAt).toBeLessThanOrEqual(receivedBy - 200_000);
  });

  it("expires an entry at fetchedAt plus the smaller TTL", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const { rerender } = setup(<ProjectsReader />, {
      responses: [
        cachedResult({ end_cursor: "c-1" }, { age: 20, ttl: 120 }),
        REFRESHED_PAGE,
      ],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    rerender(null);
    act(() => jest.advanceTimersByTime(99_000));
    rerender(<ProjectsReader />);
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getRequestCount()).toBe(1);

    rerender(null);
    act(() => jest.advanceTimersByTime(2_000));
    rerender(<ProjectsReader />);
    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getRequestCount()).toBe(2);
  });

  it("keeps nothing without the age header", async () => {
    const { rerender } = setup(<ProjectsReader />, {
      responses: [{ status: 200, body: { end_cursor: "c-1" } }, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    rerender(null);
    rerender(<ProjectsReader />);

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getRequestCount()).toBe(2);
  });

  it("keeps no error", async () => {
    const { rerender } = setup(<ProjectsReader />, {
      responses: [{ status: 500, body: { message: "Upstream down" } }, PAGE],
    });
    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );

    rerender(null);
    rerender(<ProjectsReader />);

    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getRequestCount()).toBe(2);
  });

  it("keeps no error of a failed refetch for a later reader", async () => {
    const { rerender } = setup(<ProjectsReader />, {
      responses: [
        PAGE,
        { status: 500, body: { message: "Upstream down" } },
        REFRESHED_PAGE,
      ],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    await userEvent.click(getReader().getByRole("button", { name: "refetch" }));
    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        "Upstream down",
      ),
    );

    rerender(null);
    rerender(<ProjectsReader />);

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getReader().getByTestId("error")).toHaveTextContent("null");
    expect(getRequestCount()).toBe(3);
  });

  it("collects an entry 300 s after its last reader unmounts", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    const reader = <ProjectsReader definition={LINEAR_PROJECTS_FOR_AN_HOUR} />;
    const { rerender } = setup(reader, {
      responses: [
        cachedResult({ end_cursor: "c-1" }, { ttl: 3600 }),
        cachedResult({ end_cursor: "c-1-refreshed" }, { ttl: 3600 }),
      ],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    rerender(null);
    act(() => jest.advanceTimersByTime(299_000));
    rerender(reader);
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getRequestCount()).toBe(1);

    rerender(null);
    act(() => jest.advanceTimersByTime(301_000));
    rerender(reader);
    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getRequestCount()).toBe(2);
  });

  it("keys an entry without fresh", async () => {
    const { rerender, store } = setup(<ProjectsReader label="first" />, {
      responses: [PAGE, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getData("first")).toHaveTextContent('"c-1"'));

    await userEvent.click(
      getReader("first").getByRole("button", { name: "refetch fresh" }),
    );
    await waitFor(() =>
      expect(getData("first")).toHaveTextContent("c-1-refreshed"),
    );
    rerender(
      <>
        <ProjectsReader label="first" />
        <ProjectsReader label="second" />
      </>,
    );

    await waitFor(() =>
      expect(getData("second")).toHaveTextContent("c-1-refreshed"),
    );
    expect(getRequestCount()).toBe(2);
    expect(getReadEntries(store)).toHaveLength(1);
  });

  it("sends read: true, and shows not-cacheable as its error", async () => {
    setup(<ProjectsReader />, {
      responses: [
        {
          status: 400,
          body: {
            message: "This action doesn't cache its result.",
            "error-code": "not-cacheable",
          },
        },
      ],
    });

    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        '"errorCode":"not-cacheable"',
      ),
    );
    expect(getData()).toHaveTextContent("null");
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
    ]);
    expect(getRequestIds()).toEqual([null]);
  });

  it("passes the seconds of Retry-After as retryAfter", async () => {
    setup(<ProjectsReader />, {
      responses: [
        {
          status: 429,
          body: { message: "Too many", "error-code": "too-many-requests" },
          headers: { "Retry-After": "540" },
        },
      ],
    });

    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        '"retryAfter":540',
      ),
    );
  });

  it("refetch skips memory and sends no fresh", async () => {
    const refreshed = defer<ExecuteResponse>();
    setup(<ProjectsReader />, { responses: [PAGE, refreshed.promise] });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getReader().getByTestId("fetching")).toHaveTextContent("idle");

    await userEvent.click(getReader().getByRole("button", { name: "refetch" }));

    await waitFor(() =>
      expect(getReader().getByTestId("fetching")).toHaveTextContent("fetching"),
    );
    expect(getData()).toHaveTextContent('"c-1"');
    expect(getReader().getByTestId("status")).toHaveTextContent("idle");

    refreshed.resolve(REFRESHED_PAGE);

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getReader().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true },
    ]);
  });

  it("refetch({ fresh: true }) sends fresh: true", async () => {
    setup(<ProjectsReader />, { responses: [PAGE, REFRESHED_PAGE] });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    await userEvent.click(
      getReader().getByRole("button", { name: "refetch fresh" }),
    );

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getRequestBodies()[1]).toEqual({
      parameters: { first: 50 },
      read: true,
      fresh: true,
    });
  });

  it("refetch({ fresh: true }) sends fresh: true after a read in flight", async () => {
    const firstPage = defer<ExecuteResponse>();
    setup(<ProjectsReader />, {
      responses: [firstPage.promise, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getRequestCount()).toBe(1));

    await userEvent.click(
      getReader().getByRole("button", { name: "refetch fresh" }),
    );
    firstPage.resolve(PAGE);

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    expect(getRequestBodies()).toEqual([
      { parameters: { first: 50 }, read: true },
      { parameters: { first: 50 }, read: true, fresh: true },
    ]);
  });

  it("shows every mounted reader of the same parameters the same result", async () => {
    setup(
      <>
        <ProjectsReader label="first" />
        <ProjectsReader label="second" />
      </>,
      { responses: [PAGE, REFRESHED_PAGE] },
    );
    await waitFor(() => expect(getData("second")).toHaveTextContent('"c-1"'));

    await userEvent.click(
      getReader("first").getByRole("button", { name: "refetch" }),
    );

    await waitFor(() =>
      expect(getData("second")).toHaveTextContent("c-1-refreshed"),
    );
    expect(getData("first")).toHaveTextContent("c-1-refreshed");
    expect(getReader("first").getByTestId("fetched-at")).toHaveTextContent(
      getReader("second").getByTestId("fetched-at").textContent ?? "",
    );
  });

  it("shows an error for an entity id that isn't one", async () => {
    setup(
      <ProjectsReader
        definition={{ ...LINEAR_PROJECTS, entityId: "not an entity id" }}
      />,
    );

    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        "Invalid action id: not an entity id",
      ),
    );
    expect(getRequestCount()).toBe(0);
  });

  it("waits while enabled is false", async () => {
    const { rerender, store } = setup(<ProjectsReader enabled={false} />, {
      responses: [PAGE],
    });

    expect(getReader().getByTestId("status")).toHaveTextContent("idle");
    expect(getData()).toHaveTextContent("null");
    expect(getReadEntries(store)).toHaveLength(0);

    rerender(<ProjectsReader enabled />);

    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getRequestCount()).toBe(1);
  });

  it("takes only a definition with a cache", () => {
    jest.spyOn(console, "error").mockImplementation(() => undefined);
    const { cache: _cache, ...uncachedProjects } = LINEAR_PROJECTS;

    function UncachedReader() {
      // @ts-expect-error a read takes only a schema entry with a cache
      useActionQuery(uncachedProjects, { first: 50 });
      return null;
    }

    expect(() => setup(<UncachedReader />)).toThrow(
      'The HTTP action "linearProjects" has no cache',
    );
    expect(getRequestCount()).toBe(0);
  });

  it("shows an error when the bundle has no queryHttpAction", async () => {
    setup(<ProjectsReader />, { bundleExports: { getLoginStatus } });

    await waitFor(() =>
      expect(getReader().getByTestId("error")).toHaveTextContent(
        "This Metabase instance can't run useActionQuery",
      ),
    );
    expect(getRequestCount()).toBe(0);
  });

  it("answers useActionQuery from dataAppActions mocks", async () => {
    // The test provider installs its own bundle, and refuses to replace one.
    delete window.METABASE_EMBEDDING_SDK_BUNDLE;
    const linearProjects: MetabaseActionMock = {
      definition: LINEAR_PROJECTS,
      respond: () => Promise.resolve({ end_cursor: "c-1" }),
    };

    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader />
      </MetabaseTestProvider>,
    );

    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    expect(getReader().getByTestId("fetched-at")).not.toHaveTextContent("null");
  });
});

type ProjectsReaderProps = {
  label?: string;
  definition?: Omit<typeof LINEAR_PROJECTS, "entityId" | "cache"> & {
    entityId: string;
    cache: { ttlSeconds: number };
  };
  parameters?: { first: number; after?: string };
  enabled?: boolean;
};

function ProjectsReader({
  label = "reader",
  definition = LINEAR_PROJECTS,
  parameters = { first: 50 },
  enabled,
}: ProjectsReaderProps) {
  const { data, error, isLoading, isFetching, fetchedAt, refetch } =
    useActionQuery(definition, parameters, { enabled });

  return (
    <section aria-label={label}>
      <button onClick={() => refetch()}>refetch</button>
      <button onClick={() => refetch({ fresh: true })}>refetch fresh</button>
      <div data-testid="status">{isLoading ? "loading" : "idle"}</div>
      <div data-testid="fetching">{isFetching ? "fetching" : "idle"}</div>
      <div data-testid="data">
        {data === null ? "null" : JSON.stringify(data)}
      </div>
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

const getReader = (label = "reader") =>
  within(screen.getByRole("region", { name: label }));

const getData = (label?: string) => getReader(label).getByTestId("data");

const getRequestCount = () => fetchMock.callHistory.calls(EXECUTE_PATH).length;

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

function getRequestIds() {
  return fetchMock.callHistory
    .calls(EXECUTE_PATH)
    .map((call) =>
      new Headers(call.options.headers).get("x-metabase-request-id"),
    );
}

type SetupOpts = {
  responses?: (ExecuteResponse | Promise<ExecuteResponse>)[];
  bundleExports?: Partial<MetabaseEmbeddingSdkBundleExports>;
};

function setup(
  readers: ReactNode,
  {
    responses = [],
    bundleExports = { queryHttpAction, watchHttpAction, getLoginStatus },
  }: SetupOpts = {},
) {
  const pendingResponses = [...responses];
  fetchMock.post(EXECUTE_PATH, () => {
    const response = pendingResponses.shift();
    if (response === undefined) {
      throw new Error("No response left for the HTTP action");
    }
    return response;
  });

  const { state } = setupSdkState();

  const { rerender, store } = renderWithSDKProviders(<>{readers}</>, {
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
