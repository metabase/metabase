import userEvent from "@testing-library/user-event";
import type { ReactNode } from "react";

import { screen, waitFor, within } from "__support__/ui";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import {
  type ExecuteResponse,
  LINEAR_PROJECTS,
  LINEAR_PROJECTS_EXECUTE_PATH,
  cachedResult,
  getReadEntries,
  getRequestCount,
  respondInOrder,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { defer } from "metabase/utils/promise";

import {
  type RenderReadersOpts,
  renderReaders,
} from "../use-action/tests/setup";

import { useActionQuery } from "./use-action-query";

const PAGE = cachedResult({ end_cursor: "c-1" });
const REFRESHED_PAGE = cachedResult({ end_cursor: "c-1-refreshed" });

const NO_ACCESS: ExecuteResponse = {
  status: 403,
  body: {
    message: "You don't have access to this action.",
    "error-code": "no-access",
  },
};

describe("useActionQuery", () => {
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
    await waitFor(() =>
      expect(getReader().getByTestId("fetching")).toHaveTextContent("fetching"),
    );

    nextPage.resolve(cachedResult({ end_cursor: "c-2" }));

    await waitFor(() => expect(getData()).toHaveTextContent("c-2"));
    expect(getReader().getByTestId("status")).toHaveTextContent("idle");
    expect(getReader().getByTestId("fetching")).toHaveTextContent("idle");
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

  it("shows every mounted reader of the same parameters the same result, from one entry that fresh isn't part of the key of", async () => {
    const { store } = setup(
      <>
        <ProjectsReader label="first" />
        <ProjectsReader label="second" />
      </>,
      { responses: [PAGE, REFRESHED_PAGE] },
    );
    await waitFor(() => expect(getData("second")).toHaveTextContent('"c-1"'));

    await userEvent.click(
      getReader("first").getByRole("button", { name: "refetch fresh" }),
    );

    await waitFor(() =>
      expect(getData("second")).toHaveTextContent("c-1-refreshed"),
    );
    expect(getData("first")).toHaveTextContent("c-1-refreshed");
    expect(getReader("first").getByTestId("fetched-at")).toHaveTextContent(
      getReader("second").getByTestId("fetched-at").textContent ?? "",
    );
    expect(getRequestCount()).toBe(2);
    expect(getReadEntries(store)).toHaveLength(1);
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

  it("can execute an action the bundle lists as runnable", async () => {
    setup(<ProjectsReader enabled={false} />, {
      runnableActions: [LINEAR_PROJECTS.entityId],
    });
    expect(getReader().getByTestId("can-execute")).toHaveTextContent("true");
  });

  it("reads nothing, and isn't loading, when the viewer can't run the action", async () => {
    const { store } = setup(<ProjectsReader />, {
      responses: [PAGE],
      runnableActions: [],
    });

    expect(getReader().getByTestId("can-execute")).toHaveTextContent("false");
    expect(getReader().getByTestId("status")).toHaveTextContent("idle");
    await userEvent.click(getReader().getByRole("button", { name: "refetch" }));
    expect(getData()).toHaveTextContent("null");
    expect(getReader().getByTestId("error")).toHaveTextContent("null");
    expect(getReader().getByTestId("fetching")).toHaveTextContent("idle");
    expect(getReader().getByTestId("fetched-at")).toHaveTextContent("null");
    expect(getReadEntries(store)).toHaveLength(0);
    expect(getRequestCount()).toBe(0);
  });

  it("stops reading, for every hook of the action, once a read answers no-access", async () => {
    setup(
      <>
        <ProjectsReader />
        <ProjectsReader
          label="other"
          parameters={{ first: 10 }}
          enabled={false}
        />
      </>,
      { responses: [NO_ACCESS] },
    );

    await waitFor(() =>
      expect(getReader().getByTestId("can-execute")).toHaveTextContent("false"),
    );
    expect(getReader("other").getByTestId("can-execute")).toHaveTextContent(
      "false",
    );
    expect(getReader().getByTestId("error")).toHaveTextContent("null");

    await userEvent.click(getReader().getByRole("button", { name: "refetch" }));

    expect(getRequestCount()).toBe(1);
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
  const { data, error, isLoading, isFetching, fetchedAt, refetch, canExecute } =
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
        {error === null ? "null" : JSON.stringify(error.data)}
      </div>
      <div data-testid="fetched-at">
        {fetchedAt === null ? "null" : fetchedAt.getTime()}
      </div>
      <div data-testid="can-execute">{String(canExecute)}</div>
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
  respondInOrder(LINEAR_PROJECTS_EXECUTE_PATH, responses);
  return renderReaders(readers, renderOpts);
}
