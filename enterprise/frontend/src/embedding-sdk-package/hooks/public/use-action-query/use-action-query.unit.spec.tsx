import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { type ReactNode, useEffect, useState } from "react";

import { screen, waitFor, within } from "__support__/ui";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import { defer } from "metabase/utils/promise";

import {
  type ExecuteResponse,
  LINEAR_PROJECTS,
  LINEAR_PROJECTS_EXECUTE_PATH,
  cachedResult,
  getReadEntries,
  getRequestCount,
} from "../use-action/tests/fixtures";
import {
  type RenderReadersOpts,
  renderReaders,
} from "../use-action/tests/setup";

import { useActionQuery } from "./use-action-query";

const PAGE = cachedResult({ end_cursor: "c-1" });
const REFRESHED_PAGE = cachedResult({ end_cursor: "c-1-refreshed" });

describe("useActionQuery", () => {
  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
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

  it("keeps refetch the same across a refetch, so an effect keyed on it reads once", async () => {
    const renders: ReaderRender[] = [];
    setup(<StaleProjectsReader renders={renders} />, {
      responses: [PAGE, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));
    const refetch = renders.at(-1)?.refetch;

    await userEvent.click(getReader().getByRole("button", { name: "stale" }));

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    await waitFor(() =>
      expect(getReader().getByTestId("fetching")).toHaveTextContent("idle"),
    );
    expect(renders.at(-1)?.refetch).toBe(refetch);
    expect(getRequestCount()).toBe(2);
  });

  it("isn't fetching once a refetch's result shows", async () => {
    const renders: ReaderRender[] = [];
    setup(<StaleProjectsReader renders={renders} />, {
      responses: [PAGE, REFRESHED_PAGE],
    });
    await waitFor(() => expect(getData()).toHaveTextContent('"c-1"'));

    await userEvent.click(getReader().getByRole("button", { name: "stale" }));

    await waitFor(() => expect(getData()).toHaveTextContent("c-1-refreshed"));
    await waitFor(() =>
      expect(getReader().getByTestId("fetching")).toHaveTextContent("idle"),
    );
    expect(
      renders.filter(
        ({ cursor, isFetching }) => cursor === "c-1-refreshed" && isFetching,
      ),
    ).toEqual([]);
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
});

type ProjectsReaderProps = {
  label?: string;
  parameters?: { first: number; after?: string };
  enabled?: boolean;
};

function ProjectsReader({
  label = "reader",
  parameters = { first: 50 },
  enabled,
}: ProjectsReaderProps) {
  const { data, error, isLoading, isFetching, fetchedAt, refetch } =
    useActionQuery(LINEAR_PROJECTS, parameters, { enabled });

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

type ReaderRender = {
  refetch: unknown;
  cursor: string | null;
  isFetching: boolean;
};

/**
 * Refetches once "stale" is clicked, in an effect keyed on `refetch` as exhaustive-deps asks, and lists what each of
 * its renders shows.
 */
function StaleProjectsReader({ renders }: { renders: ReaderRender[] }) {
  const [isStale, setIsStale] = useState(false);
  const { data, isFetching, refetch } = useActionQuery(LINEAR_PROJECTS, {
    first: 50,
  });

  useEffect(() => {
    renders.push({ refetch, cursor: data?.end_cursor ?? null, isFetching });
  });
  useEffect(() => {
    if (isStale) {
      void refetch();
    }
  }, [isStale, refetch]);

  return (
    <section aria-label="reader">
      <button onClick={() => setIsStale(true)}>stale</button>
      <div data-testid="fetching">{isFetching ? "fetching" : "idle"}</div>
      <div data-testid="data">
        {data === null ? "null" : JSON.stringify(data)}
      </div>
    </section>
  );
}

const getReader = (label = "reader") =>
  within(screen.getByRole("region", { name: label }));

const getData = (label?: string) => getReader(label).getByTestId("data");

type SetupOpts = RenderReadersOpts & {
  responses?: (ExecuteResponse | Promise<ExecuteResponse>)[];
};

function setup(
  readers: ReactNode,
  { responses = [], ...renderOpts }: SetupOpts = {},
) {
  const pendingResponses = [...responses];
  fetchMock.post(LINEAR_PROJECTS_EXECUTE_PATH, () => {
    const response = pendingResponses.shift();
    if (response === undefined) {
      throw new Error("No response left for the HTTP action");
    }
    return response;
  });

  return renderReaders(readers, renderOpts);
}
