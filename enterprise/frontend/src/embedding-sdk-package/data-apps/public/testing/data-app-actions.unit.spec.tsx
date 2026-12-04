import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { useDataAppAction } from "embedding-sdk-package/hooks/public/use-action";
import { useActionInfiniteQuery } from "embedding-sdk-package/hooks/public/use-action-infinite-query";
import { useActionQuery } from "embedding-sdk-package/hooks/public/use-action-query";
import { defineAction } from "embedding-sdk-package/hooks/public/use-action/define-action";
import {
  type MetabaseTestOptions,
  MetabaseTestProvider,
} from "embedding-sdk-package/testing/components/MetabaseTestProvider";

import { mockDataAppAction, mockDataAppActionError } from "./data-app-actions";

type RefundButtonProps = {
  parameters: { id: number; status?: string };
};

type SetupOpts = {
  parameters?: RefundButtonProps["parameters"];
  dataAppActions?: MetabaseTestOptions["dataAppActions"];
};

const ORDERS_TABLE = {
  type: "table",
  id: 1,
  fields: {
    id: {
      type: "column",
      fieldId: 100,
      tableId: 1,
      name: "ID",
      slug: "id",
      jsType: "number",
    },
    status: {
      type: "column",
      fieldId: 101,
      tableId: 1,
      name: "STATUS",
      slug: "status",
      jsType: "string",
    },
  },
} as const;

const REFUND_ORDER = defineAction({
  entityId: "refundOrderEntity",
  kind: "row/update",
  table: ORDERS_TABLE,
});

function DiscountButton({ parameters }: { parameters: { deal_id: number } }) {
  const { execute, result } = useDataAppAction(REQUEST_DISCOUNT);

  return (
    <div>
      <button onClick={() => execute(parameters)}>Request</button>
      {result && <p>Discount {result.status}</p>}
    </div>
  );
}

function ProjectsReader({
  parameters,
}: {
  parameters: { first: number; after?: string };
}) {
  const { data, error, fetchedAt } = useActionQuery(
    LINEAR_PROJECTS,
    parameters,
  );

  return (
    <div>
      {data && <p>Cursor {data.end_cursor}</p>}
      {fetchedAt !== null && <p>Fetched</p>}
      {error && (
        <p>
          {error.data.message}
          {error.data.errorCode &&
            ` (${error.data.errorCode}, upstream ${error.data.upstreamStatus}, retry after ${error.retryAfter} s)`}
        </p>
      )}
    </div>
  );
}

function ProjectsPager() {
  const { pages, hasNextPage, fetchNextPage, refetch } = useActionInfiniteQuery(
    LINEAR_PROJECTS,
    {
      params: { first: 50 },
      getNextParams: (lastPage) =>
        lastPage.has_next_page === true && lastPage.end_cursor !== undefined
          ? { first: 50, after: lastPage.end_cursor }
          : null,
    },
  );

  return (
    <div>
      <p>Cursors {pages.map((page) => page.end_cursor).join(", ")}</p>
      {hasNextPage && (
        <button onClick={() => fetchNextPage()}>Next page</button>
      )}
      <button onClick={() => refetch()}>Refetch</button>
    </div>
  );
}

function ProjectsErrorsReader() {
  const { error } = useActionQuery(LINEAR_PROJECTS, { first: 50 });

  if (!error) {
    return null;
  }

  return (
    <p>
      {error.data.message}
      {error.data.errors === undefined ? " without errors" : " with errors"}
    </p>
  );
}

function RefundErrorsButton() {
  const { execute, error } = useDataAppAction(REFUND_ORDER);

  return (
    <div>
      <button onClick={() => execute({ id: 1 }).catch(() => undefined)}>
        Refund
      </button>
      {error && (
        <p>
          {error.data.message}
          {error.data.errors === undefined
            ? " without errors"
            : ` with errors ${JSON.stringify(error.data.errors)}`}
        </p>
      )}
    </div>
  );
}

function RefundButton({ parameters }: RefundButtonProps) {
  const { execute, result, error } = useDataAppAction(REFUND_ORDER);
  const [thrownMessage, setThrownMessage] = useState("");

  function handleClick() {
    return execute(parameters).catch((thrown: unknown) =>
      setThrownMessage(thrown instanceof Error ? thrown.message : ""),
    );
  }

  return (
    <div>
      <button onClick={handleClick}>Refund</button>
      {result && <p>Refunded {result["rows-updated"]} order</p>}
      {error && <p>{error.data.message}</p>}
      {error?.data.errors?.status && <p>{error.data.errors.status}</p>}
      {thrownMessage && <p>{thrownMessage}</p>}
    </div>
  );
}

async function setup({
  parameters = { id: 1 },
  dataAppActions,
}: SetupOpts = {}) {
  render(
    <MetabaseTestProvider dataAppActions={dataAppActions}>
      <RefundButton parameters={parameters} />
    </MetabaseTestProvider>,
  );

  await userEvent.click(await screen.findByRole("button", { name: "Refund" }));
}

describe("mockDataAppAction", () => {
  it("resolves action with mocked result and records parameters", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    await setup({
      parameters: { id: 7, status: "refunded" },
      dataAppActions: [refund],
    });

    expect(await screen.findByText("Refunded 1 order")).toBeInTheDocument();
    expect(refund.calls()).toEqual([
      { parameters: { id: 7, status: "refunded" } },
    ]);
    expect(refund.lastCall()).toEqual({
      parameters: { id: 7, status: "refunded" },
    });
  });

  it("rejects action that has no mock", async () => {
    await setup();

    expect(
      await screen.findByText(/No mock for action "refundOrderEntity"/),
    ).toBeInTheDocument();
  });

  it("rejects parameters that do not match action", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    // @ts-expect-error `id` is a number; the mock checks it at runtime too
    await setup({ parameters: { id: "7" }, dataAppActions: [refund] });

    expect(
      await screen.findByText(/"id" must be a number value/),
    ).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });

  it("rejects parameters that are not columns of action table", async () => {
    const refund = mockDataAppAction(REFUND_ORDER, { "rows-updated": 1 });

    await setup({
      // @ts-expect-error `note` is not a column of the table
      parameters: { id: 7, note: "Damaged" },
      dataAppActions: [refund],
    });

    expect(
      await screen.findByText(/"note" is not a column of the action's table/),
    ).toBeInTheDocument();
    expect(refund.calls()).toHaveLength(0);
  });
});

describe("mockDataAppAction with an HTTP action", () => {
  it("resolves useAction's execute with the mocked result", async () => {
    const requestDiscount = mockDataAppAction(REQUEST_DISCOUNT, {
      status: "pending",
    });
    render(
      <MetabaseTestProvider dataAppActions={[requestDiscount]}>
        <DiscountButton parameters={{ deal_id: 7 }} />
      </MetabaseTestProvider>,
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Request" }),
    );

    expect(await screen.findByText("Discount pending")).toBeInTheDocument();
    expect(requestDiscount.calls()).toEqual([{ parameters: { deal_id: 7 } }]);
  });

  it("answers useActionQuery with the result for its parameters", async () => {
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, ({ after }) => ({
      end_cursor: after === undefined ? "c-1" : `${after}-next`,
    }));
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50, after: "c-4" }} />
      </MetabaseTestProvider>,
    );

    expect(await screen.findByText("Cursor c-4-next")).toBeInTheDocument();
    expect(screen.getByText("Fetched")).toBeInTheDocument();
    expect(linearProjects.lastCall()).toEqual({
      parameters: { first: 50, after: "c-4" },
    });
  });

  it("answers useActionInfiniteQuery with a page for each parameters, and every page again on refetch", async () => {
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
    expect(await screen.findByText("Cursors c-1")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    expect(await screen.findByText("Cursors c-1, c-2")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Next page" }),
    ).not.toBeInTheDocument();
    expect(linearProjects.calls()).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
    ]);

    await userEvent.click(screen.getByRole("button", { name: "Refetch" }));

    await waitFor(() => expect(linearProjects.calls()).toHaveLength(4));
    expect(linearProjects.calls().slice(2)).toEqual([
      { parameters: { first: 50 } },
      { parameters: { first: 50, after: "c-1" } },
    ]);
    expect(screen.getByText("Cursors c-1, c-2")).toBeInTheDocument();
  });

  it("rejects parameters that the action doesn't have", async () => {
    const linearProjects = mockDataAppAction(LINEAR_PROJECTS, {
      end_cursor: "c-1",
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader
          // @ts-expect-error the mock checks the parameters at runtime too
          parameters={{ first: 50, cursor: "c-1" }}
        />
      </MetabaseTestProvider>,
    );

    expect(
      await screen.findByText(/"cursor" is not a parameter of the action/),
    ).toBeInTheDocument();
    expect(linearProjects.calls()).toHaveLength(0);
  });
});

describe("mockDataAppActionError with an HTTP action", () => {
  it("rejects useActionQuery with the error code, upstream status and Retry-After", async () => {
    const linearProjects = mockDataAppActionError(LINEAR_PROJECTS, {
      status: 429,
      message: "Too many requests",
      errorCode: "too-many-requests",
      upstreamStatus: 429,
      retryAfter: 540,
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsReader parameters={{ first: 50 }} />
      </MetabaseTestProvider>,
    );

    expect(
      await screen.findByText(
        "Too many requests (too-many-requests, upstream 429, retry after 540 s)",
      ),
    ).toBeInTheDocument();
    expect(linearProjects.lastCall()).toEqual({ parameters: { first: 50 } });
  });
});

describe("mockDataAppActionError with an upstream refusal", () => {
  it("rejects without the field errors the server sets only for invalid parameters", async () => {
    const linearProjects = mockDataAppActionError(LINEAR_PROJECTS, {
      status: 400,
      message: "Upstream refused",
      errorCode: "upstream-rejected",
      upstreamStatus: 403,
    });
    render(
      <MetabaseTestProvider dataAppActions={[linearProjects]}>
        <ProjectsErrorsReader />
      </MetabaseTestProvider>,
    );

    expect(
      await screen.findByText("Upstream refused without errors"),
    ).toBeInTheDocument();
  });
});

describe("mockDataAppActionError", () => {
  it("rejects action with mocked error and field errors", async () => {
    const refund = mockDataAppActionError(REFUND_ORDER, {
      status: 400,
      message: "Refund failed",
      errors: { status: "Status is required" },
    });

    await setup({ dataAppActions: [refund] });

    expect(await screen.findByText("Refund failed")).toBeInTheDocument();
    expect(screen.getByText("Status is required")).toBeInTheDocument();
    expect(refund.lastCall()).toEqual({ parameters: { id: 1 } });
  });

  it("rejects a data action without field errors with the empty map the server sends", async () => {
    const refund = mockDataAppActionError(REFUND_ORDER, {
      status: 400,
      message: "Other rows refer to this row so it cannot be deleted.",
    });
    render(
      <MetabaseTestProvider dataAppActions={[refund]}>
        <RefundErrorsButton />
      </MetabaseTestProvider>,
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Refund" }),
    );

    expect(
      await screen.findByText(
        "Other rows refer to this row so it cannot be deleted. with errors {}",
      ),
    ).toBeInTheDocument();
  });
});
